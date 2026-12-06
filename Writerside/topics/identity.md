# Recognising a device that comes back

Four friends are playing a game. One phone drops off the Wi-Fi for a minute.
When it comes back, it should sit in its own seat again. Nobody should have
to tap a thing.

kuilt makes that happen. Each device keeps a secret key that never leaves it.
When the phone comes back, it proves it still holds that key. The room knows
it, and lets it back in.

![A phone leaves and comes back. First visit: it makes a key and the host signs it a pass. Away: it keeps both. Back: it shows the pass and signs a fresh challenge, and the host lets it back in.](identity-return.svg)

A person is more than one phone, though. Maya plays on her phone and her
laptop, under three names. Each name is a **persona**, and every device she
owns can use any of them. No room can tell the names belong to one person.
[One person, many names](identity-personas.md) shows how.

## The pieces, in the order a phone meets them {id="pieces"}

**A key that stays on the device.** The first time the app runs, the phone
makes a key. It lives where the platform keeps its secrets: the Keychain on an
iPhone, the Keystore on Android, a key the page cannot read in a browser. A
phone that comes back with the same key is the same device.
[Keeping the device key](identity-key-stores.md) has the one call per platform.

**A public name for the key.** Other devices know this one by a short string
that starts `did:key:zDn`. Anyone may store it, compare it, and check a
signature with it. Nobody can sign with it. In code it is a `DidKey`, and the
key behind it is a `DeviceKey`.

**A pass.** When the host lets a phone in, it signs it a note: *this key may
come back until 3 pm.* That note is a **grant**. The phone keeps it and shows
it when it returns. It is not a secret, since it is useless without the key it
names. While the phone stays connected, the host keeps renewing it.

**The room's check.** A returning phone shows its pass and signs a fresh
challenge from the host. The host checks that it signed the pass itself, that
the pass names the key that just signed, that it is for this room, and that it
has not run out or been revoked. If every answer is yes, the phone is back,
and nobody was asked.

**Revoking.** A phone is lost. The host revokes its key, and every pass issued
to it before that moment stops working. Revoking is not a ban, though. A
revoked phone that knocks again is a newcomer, and the host decides it like
anyone else.

**A proof for a server.** Sometimes a server wants to know which device is
knocking before any room exists, on a request that carries only a web address.
The device signs a one-time proof into that address.
[Proving a device to a server](identity-server-proof.md) shows both ends.

## What your app writes {id="code"}

Very little. Give the room factory the device's key store, once, at launch.
Every room it makes then proves this device's key when it says hello:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#returnIsAutomaticSample -->
```kotlin
public suspend fun returnIsAutomaticSample(
    loom: Loom,
    scope: CoroutineScope,
    clock: () -> Instant,
    keyStore: DeviceKeyStore,
    deviceId: () -> String,
    tag: Tag,
): Room {
    // One store per device, opened once at launch and shared by every room: it IS the device. In an
    // app that is DeviceKeyStore.platform(…); a fresh InMemoryDeviceKeyStore() every launch makes a
    // new device every launch, and nothing comes back. Beside it, the app's own id for the device,
    // read at every join, so a join after the app minted a new id sends the new one.
    val factory = SeamRoomFactory(loom = loom, scope = scope, clock = clock, deviceKeyStore = keyStore, actAs = { ActAs.Device }, deviceId = deviceId)
    // The first join and the join after an app kill are the same call. A torn link needs none: keep
    // the room, and on a loom that heals its seam in place it says Hello again by itself.
    return factory.join(tag, memberName = "Ada")
}
```

The host decides who gets in the first time, and for how long a pass lasts.
[Letting devices back in](identity-rooms.md) walks through that side.

## Where to go next {id="next"}

- [Letting devices back in](identity-rooms.md): the host's rules, telling a
  returning member from a stranger, and revoking a lost phone.
- [One person, many names](identity-personas.md): personas, the names a
  person shows to rooms from every device they own, kept apart from each other.
- [Keeping the device key](identity-key-stores.md): where the key lives on
  each platform, and what wipes it.
- [Proving a device to a server](identity-server-proof.md): checking a key on
  a plain request or a WebSocket upgrade.
- [Signing your own messages](identity-app-signatures.md): a move, a vote or a
  note that others can check came from this device.
- [What identity protects](identity-security.md): the promises, the limits,
  the cryptography and the test behind each claim. Start here if you are
  reviewing kuilt for security.

## The honest limits {id="limits"}

- **On its own, a key names a device, not a person.** Two tabs of one
  browser share one key. A phone restored from a backup gets a new key, and is
  a new device on purpose. To recognise a person across their devices, use a
  [persona](identity-personas.md).
- **Name a device by its key, never by its peer id.** On most fabrics a peer
  chooses its own id, and another device can take the id of a member who has
  dropped. [What identity protects](identity-security.md#protected) spells out
  exactly when.
- **Revoking voids passes. It removes nobody.** A device in the room keeps its
  seat until it leaves. To keep a device out, your admission policy refuses it.

The keys, names, passes and checks live in `:kuilt-identity`. The room that
puts them to work is `:kuilt-session`. The server proof's Ktor glue is in
`:kuilt-websocket`.
