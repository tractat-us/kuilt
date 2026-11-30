# Signing your own messages

A chess app sends a move. The other player wants to know it really came from
their opponent's phone, and that nobody changed it on the way. The device
already has a key for coming back to rooms. Your app can sign with it too.

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDeviceKeySigns -->
```kotlin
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
```

In an app, the key comes from the device's key store,
`store.deviceKey()`, so it is the same key tomorrow. The other side needs only
the signer's public name, a `DidKey`, which every room member's `Member.key`
already carries.

## The idea: a context names the purpose {id="context"}

A **context** is a short ASCII label, such as `"chess/move"`, saying what a
signature is for. The same bytes signed for a move do not check as a
resignation. Pick one context per kind of message, and check against the
context you expect, never one read off the wire. `verifyApp` throws
`IllegalArgumentException` for a context `signApp` would refuse, so a verifier
that does take the context from the wire must check it first.

## What a signature proves, and what it does not {id="proves"}

It proves three things: this key signed, for this context, these exact bytes.
Nothing else is in it. kuilt adds no time, no nonce and no room. So:

- **A signed message can be sent again.** If a move must count once, put a
  move number, a game id, or anything else that makes it unique inside the
  message, and check it.
- **It names a device, not a person.** Who holds the phone is your app's
  question.
- **A key is not unique on a roster.** Two tabs of one browser share one key.

## Why kuilt's own contexts are refused {id="kuilt-contexts"}

kuilt signs statements of its own with the same key, such as the proof that
lets a device back into a room. If an app could sign any bytes a peer handed
it, a peer could hand it one of those statements to sign. It would then hold a
proof that lets it in as this device.

So an app never signs raw bytes. `signApp` signs a fixed header, then the
message:

```
u16 tag length ‖ ASCII "app/<context>" ‖ version byte 0x01 ‖ message
```

Every kuilt statement opens with the same shape, under a tag that starts
`kuilt/`. The third byte of an app signature's bytes is always the `a` of
`app/`. The third byte of a kuilt statement is always the `k` of `kuilt/`. No
context and no message can make the two meet. The length prefix also ends the
context, so a context of `"ab"` with a message starting `"c"` signs different
bytes from `"a"` with one starting `"bc"`.

A context of `"kuilt"`, or one starting `"kuilt/"`, is refused before
anything is signed. The raw `DeviceKey.sign` underneath is gated by
`@IdentityInternalApi`, for kuilt's own statements only. `signApp` is an
extension function rather than a member, so no key implementation can
override it to drop the header.

## Going deeper {id="deeper"}

- [What identity protects](identity-security.md#statements): every statement
  kuilt signs, and how each is kept apart from the others.
- The [`:kuilt-identity` API reference](https://tractat-us.github.io/kuilt/api/kuilt-identity/index.html)
  documents `signApp`, `verifyApp` and `DidKey.verify`.
