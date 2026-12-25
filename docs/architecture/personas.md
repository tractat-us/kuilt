# Personas

**Can the other players link me across rooms?** Under a persona you keep, yes, and on purpose: it
is how a game recognises a returning friend. Under a fresh throwaway persona for each table, no,
not from anything kuilt sends. Anonymous play is the second one. Two of your personas can't be
linked to each other either, whichever rooms they meet in.

This doc is the truth for who can link a player, from what, and what anonymous play rests on. It
binds `:kuilt-session`'s room factories, `:kuilt-identity`'s personas, the hub looms in
`:kuilt-core` and `:kuilt-websocket`, and every page that teaches them.

## The requirement

> "when we are playing games anonymously we can prove that the players can't identify based on
> the id persisting. (create a new room… new id etc.)"
>
> — Iain, 2026-12-08 (#4290)

## Observer model

Copied from #4290. "Linking" means telling that two rooms hold one player.

| | Who |
|---|---|
| **Protected** | One co-player in both rooms; colluding co-players, including a device room host. |
| **Not protected** | The hub server, which already links everything through the device token, IP and socket; and the network (IP, timing). |
| **The app's responsibility** | The app's own frames, lobby presence and display names. |

## Invariants

1.  **A persona you keep is linkable across rooms by every co-player.** The host names three
    values to every member, each the same in every room the persona joins: `Member.persona`,
    `Member.key` (the persona's key on that device) and `MemberIdentity.deviceId` (the persona's
    `StoredPersona.localDeviceId`). Apps merge a player's rows on `persona ?: key`, which needs
    exactly this. A per-room peer id hides none of it. Enforcer: by design; `review`.
2.  **Two personas can't be linked to each other at kuilt's layer**, even when one device acts as
    both. Each has its own key on the device, its own `localDeviceId` and its own peer id in each
    room, and a room presents only the passes that name its own persona. Enforcer: the
    `RoomConformanceSuite` rows `twoPersonasOnOneDeviceSendNothingInCommon` and
    `twoPersonasOnOneDeviceSendNothingInCommonAcrossReconnect`, which compare every byte two
    personas send. `TwoPersonaLinkControlTest` plants four different links and shows that each one
    fails the rows.
3.  **Rooms under separate fresh `ActAs.Ephemeral` personas share nothing a co-player sees.** That is for a
    persona that acts for nobody: one that shows a delegation names its person ([Current design](#current-design)).
    Anonymous play is one fresh ephemeral persona per table, the host's included. Reusing one
    across tables links them by its key and id, as with any persona. Enforcer: the two-world
    conformance row `RoomConformanceSuite.anonymousRoomsAreUnlinkableByCoPlayers` (#4285), which
    compares the raw bytes a co-player and a colluding host receive. `AnonymousRoomsLinkControlTest`
    plants a kept persona, the device as itself, one explicit peer id and a hub that names the player
    by its link's id, and shows that each one fails the row, naming the value planted.
4.  **A socket presents one id.** A channel over a `MuxClientLoom` base presents its base's id, so
    rooms that present different ids never share a socket. Until b′, each anonymous table costs a
    socket of its own, which is option (a). Enforcer: `MuxClientLoom`'s one base per identity, pinned by
    `ChosenSelfIdTest.aMuxClientLoomWeavesOneBasePerIdentity`.
5.  **Only a link to the hub server may carry rooms under different ids.** Never a mesh hub, where
    every spoke sees every other spoke's id; never a keyed hub; never a link to a player's device.
    Today invariant 4 makes this hold for every link. Enforcer, once b′ lands: the hub-link type,
    [§ Future, b′](#one-link-many-ids-b).

## Current design

**Who a room acts as** is the app's choice, a required `actAs: () -> ActAs` on every room factory
([`ActAs.kt`](../../kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/ActAs.kt)). Each
choice shows co-players this ([`Member.kt`](../../kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/Member.kt)):

| Acting as | `Member.key` | `Member.persona` | `MemberIdentity.deviceId` | Peer id | Same in every room? |
|---|---|---|---|---|---|
| `ActAs.Device` | the device key | none | the app's own id | the id the app gave its loom | all of it |
| `ActAs.Persona` | the persona's key on this device | the persona | `localDeviceId` | derived per room, or per hub over a hub link declared per hub | all but the peer id, except over a hub link declared per hub |
| `ActAs.Ephemeral`, minted per room | a fresh in-memory key | a fresh persona | none sent | derived per room | nothing |

A host's own `deviceId` is never sent, so no joiner sees it.

An agent that shows a delegation is one more link: every co-player's `Member.actingFor` names its person.
So two rooms whose agents act for one person can be linked, even under fresh ephemeral personas. An agent
that must not be linked to its person shows no delegation (`DelegationSource.None`).

- **Peer ids.** A persona's room presents an id derived from its key on this device and the room
  it dials, starting `kp-` (`SeamRoomFactory.derivedPeerId`,
  [`SeamRoom.kt`](../../kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/SeamRoom.kt)).
  An explicit id passed to `join` is sent as given and links whatever it is shared between.
- **One peer id per persona per hub.** A hub link the app declares per hub
  (`derivedIds = DerivedIdScope.PerHub(url)` on `KtorClientLoom` or `KtorHubLinkLoom`) has a stored
  persona derive its id over the hub's origin and path instead of the room, so all of that
  persona's rooms on the hub present one id. That reveals nothing the roster doesn't already show
  (invariant 1). Two personas still get two ids, another hub gets another, and an ephemeral persona
  stays per room. The loom dials no other hub, and a `CompositeLoom` is always per room, since a
  ply it attaches later may be a peer fabric
  ([`PeerIdDerivation.kt`](../../kuilt-session/src/commonMain/kotlin/us/tractat/kuilt/session/PeerIdDerivation.kt)).
- **The ephemeral persona** ([`EphemeralPersona.kt`](../../kuilt-identity/src/commonMain/kotlin/us/tractat/kuilt/identity/EphemeralPersona.kt))
  is minted in memory, sends no device id, signs with its own key and never the device's, and
  drops any pass a host hands it. If the process dies, its seat is gone for good.
- **Sockets.** `MuxClientLoom` weaves one base per presented id
  ([`MuxClientLoom.kt`](../../kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/MuxClientLoom.kt)).
  A persona's id differs per room, so its rooms take one socket each, except over a hub link
  declared per hub, where they share one. On a hub, a room
  presents its link's own id ([`RoomHubSeam.kt`](../../kuilt-core/src/commonMain/kotlin/us/tractat/kuilt/core/RoomHubSeam.kt)),
  so one link carries one identity.
- **Keyed hubs.** A `KtorHubLinkLoom` built with `keyedHub = true`
  ([`KtorHubLinkLoom.kt`](../../kuilt-websocket/src/commonMain/kotlin/us/tractat/kuilt/websocket/KtorHubLinkLoom.kt))
  makes a persona's ids `<did:key>/kp-…`, one key across that persona's rooms. On a mesh hub,
  where every spoke sees every other spoke's id, anyone on the hub can tell those rooms are one
  persona's.
- **Proof today.** The two-persona rows of invariant 2 and the two-world row of invariant 3 run in
  `:kuilt-conformance`. The two-world row's checker, `TwoWorldComparison`, and its capture,
  `RecordingLoom`, are published there, so an app runs the same comparison over its own frames.
  World A is one device in two rooms, under a fresh `ActAs.Ephemeral` in each; world B is two
  devices. The row fails on any value of 8 bytes or more common to both rooms beyond what world B
  shares. The ProVerif models under `docs/superpowers/formal/` check admission and recovery for
  authentication and secrecy. None of them checks that two runs can't be told apart.

## Future

### Proof by model: ProVerif diff-equivalence

The formal counterpart: one device in two rooms against two devices, for a co-player observer and
for colluding co-players with the host. The hub server is the model's documented non-goal: it must
show the hub *can* link. Optional, beside the test. Issue: #4286. Folds into
[`identity-security.md`](../../Writerside/topics/identity-security.md#runs).

### One link, many ids (b′)

One link to the hub server carries rooms under distinct ids. A new hub control word lets each
channel present its own id, and the link's id never reaches a room. Takeover rules are judged per
channel. A wire change, so `ProtocolVersion` goes up by one. Issue: #4287.

`MuxClientLoom` shares a base across ids only when the base declares, by type, that its far end is
the hub server, the hub advertised the capability, and the base has exactly one far side. A peer
fabric, a mesh hub and a keyed hub refuse the type. The app still declares it, since any device can
run `MuxServerLoom`. Issue: #4288. Together they retire invariant 4's socket-per-table cost and
become invariant 5's enforcer. Folds into
[`identity-personas-throwaway.md`](../../Writerside/topics/identity-personas-throwaway.md#guests).

### A stored one-room persona

Deferred. A persona stored for one room and forgotten when the game ends, so an anonymous seat
survives the app being killed. It must keep every property of invariant 3. Taken up only if a
consumer reports a lost anonymous seat that matters. Issue: #4289. Folds into
[`identity-personas-throwaway.md`](../../Writerside/topics/identity-personas-throwaway.md#guests).

## Settled — don't reopen

- **(c) Rooms acting as the device, for anonymity.** Rejected: the device key is the same in every
  room. (#4290, #4292)
- **(b), one peer id per persona per hub, for anonymous tables.** Rejected: it gives one stable id
  across the hub. (#4290, #4292)
- **"One socket per room protects anonymity."** Rejected: it protects nothing against co-players
  while the roster carries persistent fields. (#4290, #4292)
- **Pushing a revocation to hosts the person never rejoins.** Out of scope. Such a host admits the
  revoked key until its pass runs out, so the pass lifetime is the ceiling on a revoked key's reach
  there, and the app picks short terms. `PersonaStore.revoke` and `revokeAsRecovery` name the hosts
  this device holds passes from (`RevocationOutcome.Revoked.hostsToTell`), and the app rejoins each
  to deliver the revocation. A host only the revoked device visited can't be named: its pass lives
  on that device. Push may return with #4196's device room. (#4294)
- **Short passes alone, with no hosts named.** Rejected: the revoking device already holds the
  passes that name the hosts it can tell, as retirement reads them. (#4294)

## Open

- **What the link proves under b′.** With a different ephemeral persona in each room there is no
  one persona to dial as, so the link proves its own identity to the hub: a device's or an
  account's. #4287 doesn't choose. (#4287)
