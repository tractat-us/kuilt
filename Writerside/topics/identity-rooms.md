# Letting devices back in

You host a room. A phone in it walks into a lift, or its owner closes the app
by mistake. When it comes back you want it in, without a prompt. You also
want a say over who gets in the first time, and how long that welcome lasts.

The device's side is one line: give the room factory its key store.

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

The host's side is a policy: who gets in, and on what terms.

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#hostAdmissionSample -->
```kotlin
public suspend fun hostAdmissionSample(
    friends: Set<DidKey>,
    blocked: StateFlow<Set<DidKey>>,
    store: DurableStore,
): HostAdmission {
    // RejectCode is open. The joiner does not know this code, so it arrives as
    // RejectCode.Unknown("not-welcome", retryable = false), and a reconnecting device stops knocking.
    val notWelcome = object : RejectCode {
        override val id: String = "not-welcome"
        override val retryable: Boolean = false
    }
    // The room checks returning passes against this list. Kept in the store, since a friend's pass
    // never expires: an in-memory list forgets on restart, and the voided passes work again.
    val revocations = RevocationList.open(store)
    val policy = AdmissionPolicy { request ->
        // `key` is the device key the joiner proved it holds. `displayName` is only its say-so.
        when {
            // The app's blocked set, never the revocations: a revocation cannot be taken back, so
            // refusing every revoked key here would ban it for good.
            request.key in blocked.value -> AdmissionDecision.Reject(notWelcome)
            request.key in friends -> AdmissionDecision.Admit(GrantTerms(Duration.INFINITE, GrantReach.AnyRoomOfIssuer))
            else -> AdmissionDecision.Admit(GrantTerms(readmitFor = 1.hours))
        }
    }
    // What the room has heard of the personas its joiners act as, kept for the same reason: a cache
    // that forgets on restart lets a device someone revoked from their persona back in.
    val personas = PersonaCache.open(store, bound = 1024)
    return HostAdmission(policy, revocations, personas)
}
```

Pass the result to whichever host entry point you use:
`RoomFactory.host(…, admission = …)`, `AdoptRole.Host(admission)` or
`ElectionLobby.start(…, admission = …)`. To let everyone in, use
`HostAdmission(AdmissionPolicy.open(), RevocationList.inMemory(), PersonaCache.inMemory(64))`.

## Three ways back {id="tiers"}

Every device proves its key when it says hello, and the host keeps a seat per
key. So a device coming back is known by the key it proves, never by a name or
a token it was handed. What happens next depends on how long it was away.

| Away for | What happens | Who is asked |
|---|---|---|
| Less than the seat hold (a minute, by default) | The same seat back, after a healed link or a relaunch | Nobody |
| Longer, but inside its pass | Back in as a new membership, marked as returning | Nobody |
| Past its pass, or revoked since | Decided like any newcomer | Your `AdmissionPolicy` |

The pass is the **grant** the host signed when it let the device in. Its term
comes from your policy's `GrantTerms(readmitFor, reach)`. A device away up to
`readmitFor` after its last contact always gets back in. Depending on when it
dropped, it may get up to one and a half times that, so the default hour gives
60 to 90 minutes. The host renews the pass every half term while the device
stays connected. If the link lost the last renewal, the host still lets the
device in on the last pass it signed. It remembers that pass until it restarts,
or until 256 later departures push it out.

`GrantReach.ThisRoom` makes a pass good in this room only. `AnyRoomOfIssuer`
makes it good in every room this host runs, which is what a friends list
wants. `Duration.INFINITE` makes a pass that never runs out.

Your policy sees newcomers only. Decide on `request.key`, the key the joiner
proved it holds. `displayName` is only what the joiner says about itself. A
policy that throws refuses that joiner with the retryable
`RejectCode.AdmissionPolicyFailed`.

## Telling a returning member from a stranger {id="events"}

The room says which arrivals are returns. The events are the host's word,
based on the key the device proved:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#whoCameBackSample -->
```kotlin
public suspend fun whoCameBackSample(room: Room) {
    room.events.collect { event ->
        when (event) {
            // The same seat under the same peer id: nothing on anyone's screen needs to change.
            is MembershipEvent.Resumed -> Unit
            is MembershipEvent.Left -> when (event.reason) {
                // The same device under a new peer id, which joins next. Move whatever you keyed on
                // event.peerId over to the reason's `by`: that Joined is not a stranger. On this
                // room's own id it means another process of this device took the seat: this room is over.
                is LeaveReason.Superseded -> Unit // "Ada is back"
                else -> Unit // gone
            }
            // A new membership. Marked when the device came back on the pass its host gave it, after
            // its seat was let go: move whatever you keyed on the mark's `previousId` over to
            // event.member.id (it is null once the host has forgotten the old id). Unmarked, it is a
            // newcomer the host's admission policy let in.
            is MembershipEvent.Joined -> when (event.returning) {
                null -> Unit // a stranger
                else -> Unit // "Ada is back", on her pass
            }
            else -> Unit
        }
    }
}
```

Anything your app keeps per member, such as a score or a seat colour, should
be keyed on `Member.key`, not on the peer id. A peer id can change hands. Two
tabs of one browser share one key and hold two seats, so do not look a member
up by its key alone either.

## Revoking a lost device {id="revoke"}

A phone is stolen. Revoke its key in the list your `HostAdmission` holds, the
one the room checks every return against:

<!-- verbatim from kuilt-session/src/commonSamples/kotlin/us/tractat/kuilt/session/AgentCookbookSamples.kt#revokeALostDeviceSample -->
```kotlin
public suspend fun revokeALostDeviceSample(admission: HostAdmission, lost: DidKey, clock: () -> Instant) {
    // One past the clock, so a pass issued in this same millisecond is void too.
    admission.revocations.revoke(lost, notBefore = clock().toEpochMilliseconds() + 1)
}
```

Every pass issued to that key before the cutoff is void, and so is every seat
admitted before it. When the device next says hello:

- **Holding only older passes**, it goes to your policy as a newcomer. If it
  asks for its old seat under that seat's own peer id, the seat is let go only
  when the policy admits it.
- **Holding a pass issued after the cutoff**, which a later admission gave it,
  it comes back on that pass without asking the policy.
- **Under a new peer id**, which a relaunched app normally sends, its old seat
  is never let go or taken over. The seat runs out beside it.

Three things revoking does not do:

- **It removes nobody.** A device in the room keeps its seat, but its pass is
  no longer renewed, so it runs out.
- **It is not a ban.** A revocation cannot be undone, so a policy that refuses
  every revoked key bans it for good. Keep your own blocked set, which you can
  undo, as the policy above does. To keep a device out, block it *and* revoke
  it.
- **It does not survive a restart in memory.** `RevocationList.inMemory()`
  forgets every revocation when the host stops, and the voided passes work
  again. A real host opens the list on a store:

<!-- verbatim from kuilt-identity/src/commonSamples/kotlin/us/tractat/kuilt/identity/IdentitySamples.kt#sampleDurableRevocations -->
```kotlin
internal suspend fun sampleDurableRevocations() {
    // The host app's store: a file, a directory, IndexedDB. In memory here.
    val store: DurableStore = InMemoryDurableStore()
    val lostPhone = DeviceKey.generate().id
    val now = 1_700_000_000_000L

    // Revoke through a list opened on the store: `revoke` returns once the list is written.
    val revocations = RevocationList.open(store)
    revocations.revoke(lostPhone, notBefore = now + 1) // one past the clock, as for any revocation

    // The host restarts. The list it opens holds the revocation, so the lost phone's old pass stays void.
    val afterRestart = RevocationList.open(store)
    check(afterRestart.notBefore(lostPhone) == now + 1)
}
```

`revoke` returns once the write is committed. A store that comes back damaged
makes `open` throw `IllegalStateException` naming the store key, rather than
quietly start from nothing.

## What a host restart keeps {id="restart"}

The host's own key comes back from its platform key store, so passes it issued
still check out. An `AnyRoomOfIssuer` pass keeps working. A `ThisRoom` pass
names the room's id, so it survives only if the app hosts under a stable id,
`host(pattern, roomId = RoomId(…), admission = …)`. An id the factory mints is
new in every process. A restarted host has no roster, so a returning device is
let in on its pass as a new membership, never into its old seat.

A room already open on a device stays with the host that let it in: that key and
that room id. If either is new after the restart, the open room ends with
`HostLost` when its reconnect window runs out. Join again to get a new room.

## Testing your policy {id="test"}

A policy is a plain function of the request, so test it without a room.
`admissionRequest` in `:kuilt-session-test` builds the request the room would
build once a joiner had proved its key:

<!-- verbatim from kuilt-session-test/src/commonSamples/kotlin/us/tractat/kuilt/session/test/AdmissionSamples.kt#admissionPolicyTestSample -->
```kotlin
@OptIn(AdmissionTestApi::class)
public suspend fun admissionPolicyTestSample(blocked: DidKey, stranger: DidKey): List<AdmissionDecision> {
    // Your policy, as your app would hand it to the room. Decide on the key; the name is say-so.
    val blockedList = setOf(blocked)
    val policy = AdmissionPolicy { request ->
        if (request.key in blockedList) {
            AdmissionDecision.Reject(RejectCode.Unknown("blocked"))
        } else {
            AdmissionDecision.Admit(GrantTerms(readmitFor = 1.hours))
        }
    }
    // The requests the room would build once each joiner had proved its key.
    return listOf(
        policy.decide(admissionRequest(blocked, displayName = "Mallory")),
        policy.decide(admissionRequest(stranger, displayName = "Ada", deviceId = "phone-1")),
    )
}
```

It is gated by `@AdmissionTestApi`. Opt in on the test class, never across
production code.

## Going deeper {id="deeper"}

- [Keeping the device key](identity-key-stores.md): a relaunch is only a
  return if the key survived it.
- [What identity protects](identity-security.md): the exact rule for a
  different key under a member's peer id, and the tests that pin each return.
- The [`:kuilt-session` API reference](https://tractat-us.github.io/kuilt/api/kuilt-session/index.html)
  documents `AdmissionPolicy`, `HostAdmission`, `GrantTerms` and
  `MembershipEvent`.
- The [cookbook's device identity entries](https://github.com/tractat-us/kuilt/blob/main/docs/agent-cookbook/session.md#device-identity--return)
  cover every edge, such as a revoked device's held seat and a policy still
  deciding when the challenge runs out.
