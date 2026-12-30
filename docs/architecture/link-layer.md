# One link layer: what a fabric brings, and what it gets

Six devices sit in a room. Two talk over Wi-Fi, one over Bluetooth, one through a browser. Somebody finds
a fault on one path: a slow phone gets dropped. If each path has its own copy of the code, it is fixed there, and the
others keep it. And if the fix changes what the phones say to each other, everybody
has to update on the same day. This page is how kuilt avoids both. A fabric brings a raw link and says what it can do. One
shared layer does the rest, once, and a newer phone can still talk to an older one (#4572).

**To write a fabric, read [`extending-fabrics.md`](../extending-fabrics.md).** This page is for those who work on the shared layer.

> **Status: built, for kuilt 0.8.** Every fabric here with a link runs on it, and none of them implements `Seam` directly.
> 0.8 is the first release whose links and rooms later ones have to be able to read: see [*The floor*](#the-floor). What it breaks is under
> [*What breaks in 0.8*](#what-breaks-in-08).

## Invariants

1. **What a link can do is said once,** and running code and the tests read the same value. Enforcer: a type.
   `Connection.traits`, `Seam.capability` and `Loom.capability()` have no default, and the suite has no flags of its own.
2. **"No" and "cannot tell" always come with a reason.** Enforcer: a type. Neither can be made without one.
3. **There is one greeting for a link.** Enforcer: a type. `LinkSeam` and `MeshSeam` take a `FormedLink`, and
   only the greeting makes one. `identified` is the one way round it, for a caller that already knows who is at the far end. Such a link has no
   feature on. No fabric here uses it.
4. **A shared feature is on for a link only when both ends offered it.** Enforcer: a type. `AgreedFeatures` is made
   from two Hellos and nothing else.
5. **A feature is one object, and cannot be added without saying which tests hold it.** Enforcer: the compiler. `LinkFeature` is
   sealed, and `SeamConformanceSuite` has a `when` over it with no `else`.
6. **From 0.8 on a new feature is optional, and never raises `MIN_SUPPORTED`.** To make one
   required is to raise the floor. Enforcer: tests that run a released build beside this one, `ReleasedBuildRoomTest` and its two siblings. They have none to
   run until 0.8 is out. No later release goes out before they do.

## Current design

### What a link says

**What a link can do is said once, by `Connection.traits`.** Whoever makes a link writes a `LinkTraits`: the
largest frame it sends and takes in, whether it is encrypted, whether it can answer a flush, whether it
is told about the path under it, and which features it has by itself (`native`). There are no defaults. A "yes" to a flush
or a path carries the call or the signal itself. `Connection.abort` has no default either, because a wrapper that
forgot it closed politely where it should cut.

- **A fact** concerns one end, and the shared layer cannot supply it. Nothing makes a plain socket encrypted.
- **A feature** takes both ends, and the shared layer supplies it. `native` is for a transport
  that has it whatever program is at the far end, as TLS has encryption. No fabric here does.

**Above the link there is one declaration too, `TransportCapability`.** `Seam.capability` and `Loom.capability()` give it,
and neither has a default, so a seam over another seam cannot forget to pass it on. The shared layer works out most of it from the links. Its fields are all required, but for two that say how a hub names its peers:

| Field | Says |
|---|---|
| `roles`, `availability` | what the fabric is for, and whether it can be used now |
| `encrypted`, `confirmsFlush`, `watchesPath` | the least that any link claims |
| `features` | for each feature: `Native`, `Shared` or `None(why)`. It is what an end *offers*. |
| `reach` | `DIRECT`; `ROUTED`, where some peers have no link to each other, so a third passes frames on; or `FLOODED`, where a broadcast also gets further than a `sendTo` |

A loom's claims are a floor: it says yes only where every seam it weaves will, once that seam has a link.
`SeamConformanceSuite` holds each seam to that, and reads these values rather than flags of its own.

`Seam.maxPayloadBytes` is not in it. It moves as links come and go, so it is a reading and not a claim.

What each says:

| Loom | `reach` | Slow reader (`PACED`) | Two links (`REPLACEABLE`) |
|---|---|---|---|
| TCP, WebSocket and WebRTC between two peers | `DIRECT` | `Shared` | `None`: one link |
| a mesh over TCP or WebSocket, `:kuilt-nw`, `:kuilt-nearby` | `DIRECT` | `Shared` | `Shared` |
| a hub's rooms | `ROUTED` | as its links | `None`: a room writes to the link last heard from |
| `GossipSeam` | `FLOODED` | `None`: a `broadcast` does not wait for a slow neighbour, and drops its oldest frames | as its links |
| `CompositeLoom` | `DIRECT`. It refuses a ply that says `FLOODED`. | the least of its plies | the least of its plies |
| `InMemoryLoom` | `DIRECT` | `None` (#4513) | `None`: no links |
| any other seam over a seam: a mux channel, `TieredSeam`, `ManagedSeam` | the furthest of what it wraps | the least of what it wraps | the least of what it wraps |

### The features

**A feature is one object, `LinkFeature`.** It holds the feature's flag, its bytes and what it does. There are two:

| Object | Kind | What it does |
|---|---|---|
| `Paced` (`PACED` below) | `OnOneLink`: it wraps a link | A slow reader is kept and a stopped one is let go ([`link-stall.md`](link-stall.md)). |
| `Replaceable` (`REPLACEABLE` below) | `AcrossLinks`: the mesh applies it, and reads its settings | Two links may join the same two peers, and both ends keep the same one ([`nw-rejoin.md`](nw-rejoin.md)). `LinkRank` is that choice. |

**What a seam needs.** A link between two peers needs nothing: it offers `PACED` and runs without. A mesh needs both. It
refuses by name a far end whose Hello lacks one. It needs no later one, so once there is a third, **one mesh runs links with different agreed
sets,** and the code for "this link lacks it" stays until the floor is raised. The links of a hub and its clients need both too, though a
`MuxServerLoom` applies `PACED` alone: see [*A hub*](#a-hub).

**Features nest.** Those on one link wrap it in turn, lowest bit nearest the wire. Outside them comes the mesh's own
byte, which says data or goodbye, as `MeshWire` says. A feature across links may put bytes in front of data,
behind that byte, and never touches a goodbye. To `PACED` all of that is just bytes, which is how `PacedConnection`
works already. So a new feature never changes the bytes of an older one. The price is a few bytes a frame.

**What adding one takes.** Take #4481, which would number every data frame:

1. the object: its bit, a run id in its settings, a number in front of each data frame, and the mark that a link
   has gone live, a mesh frame sent only where the bit is on;
2. the rule in `MeshSeam` that delivers frames from two links in number order;
3. its cases, without which the suite does not compile, and a rig that fails each;
4. its vectors and a row in the wire page.

Nothing changes in `Hello`, in `Open`, in `PACED` or in any fabric. To an older end the feature is off, and frames
come as they did before. **What stays custom is a rule across links,** like item 2 and like the choice between two
links. Only the mesh sees more than one, so it has to live there.

### The greeting

**One greeting, `FormedLink.greet`.** Two frames from each end.

```
Ann                                Bob
 Hello: who I am, what I offer  →
                                ←  Hello: who I am, what I offer
 Open: I let you in, and my     →
   settings for what is on
                                ←  Open
 data                           ↔  data
```

**`Hello` is the one TCP has, byte for byte** ([`docs/tcp-wire.md`](../tcp-wire.md)). Its 16 flags are the feature
list. That page already gives the rule: ignore a bit you do not know, and a capability is on only when both
Hellos carry it. **TCP wire version 1 does not break.** An end that sets a flag sends no data until it has
read the far Hello.

| Bit | Feature | Its settings in `Open` |
|---|---|---|
| `0x0001` | `PACED` | window, 4 bytes, at least 65,536; the largest frame this end takes in, 4 bytes, at least 9 |
| `0x0002` | `REPLACEABLE` | nonce, 16 bytes; the number of the link that this end has with you, or lost last, 8; `1` if it has none that it trusts, else `0`, 1 byte |

**`Open` is `0x11`, then the settings of each feature that is on, lowest bit first.** The agreed set gives the exact
length, and any other length ends the link. It has no version byte: a new
layout is a new bit. That counts from [the floor](#the-floor) on. Until a release has a bit, its layout may change under it, as that of
`REPLACEABLE` did with `ProtocolVersion` 33. Sizes are unsigned. With no feature on, there is no `Open`, and each body is one message as over TCP today.

**`Open` says:** "I have let you in, and I read this link." The greeting takes the `LinkAdmission` that
decides, and between two peers, taking the link is letting it in. A link is used once both `Open`s are
through. One limit of 10 s covers it all, this end's own decision included. What
comes out is a `FormedLink`: the far id, the agreed set with both ends' settings, and the principal, which is read off the
raw connection before anything wraps it.

**A native feature sets no bit.** An end whose link has it, and who sees the bit, refuses by name: the two ends
disagree about what the link is.

**A link that does not form is cut,** with `abort` and never `close`, which could wait for a far end that does not read. That holds
for a refusal, for the limit, and for a caller that is cancelled. Each refusal has a name:

| What is wrong | What is thrown |
|---|---|
| no Hello, by the limit or by the end of the link | `HelloAbsentException`, which says what was waited for |
| a bad Hello, or this end's own id | as over TCP today |
| a good Hello and then no `Open`: the far end does not let this one in, the link breaks, or the limit runs out | `LinkNotOpenedException`, which says which |
| a feature that is needed and not offered, or offered and native here | `LinkFeatureException`, with the feature |
| the admission says no | `LinkRejectedException` |
| an `Open` of another length, or with a bad setting | `LinkOpenFormatException` |
| a cancellation that is not the caller's, such as the admission's own time limit | `LinkGreetingException` |

`LinkFeatureException` and `LinkOpenFormatException` are kinds of `LinkNotOpenedException`. A far end that turns this one away
says no reason: it closes the link.

`Hello` carries the flags of what its sender offers. `AgreedFeatures` is made from two Hellos, and writes and reads
`Open`. `LinkWireVectorsTest` pins every frame, as hex written by hand.

**How an end stands with a peer is read as `Open` is written,** by which time the far `Hello` has said who the peer is. It is the
number of their link, and whether this end trusts one. A seam knows both from the links that it has, and from the last one
that it lost to each of 1,024 peers. So nobody has to keep anything from one session to the next. A new seam says that it has never had a link, and that is enough.

**What else is said first.** The greeting opens every link of a fabric here. Two things come beside it:

- **On Nearby a number comes before every frame, the greeting's too.** Nearby can lose a payload and
  carry on, and only the end that sent it may hear of that. So each payload starts with four bytes, big-endian: 0 for the
  first of a connection, one more for each, and 0 again after 2^32. A payload out of turn costs the link. Nothing follows
  the last one, so there the radio's word that it was lost costs the link instead, or, if the radio says nothing, the 10 s
  in which the far end has confirmed nothing. The four bytes count towards Nearby's 32 KiB.
- **A hub says which of its features it has in `HubControl.Hello`,** a frame of the mux on top of the link. It refuses nothing. It is not part of the
  greeting, since the link cannot know which mux is on top of it.

### A session of two

**A seam of two runs over what comes out.** `LinkSeam` takes a `FormedLink` and nothing else, and works out its whole
`capability` from it. `identified` hands it one that nobody greeted, with no feature on. A link that `PACED` finds lost
ends the seam at once, even while the app reads nothing, with `CloseReason.Error`. A far end that has merely left takes
nothing away: the app still gets every frame that arrived. The seam ends once the inbox holds the last of them, with `CloseReason.Error` where the stream was cut.
With more than the inbox holds, an app that has stopped reading would leave such a seam up for ever, `Woven` and with nobody there. So the seam also ends once
the app has taken nothing for the stall bound, with `CloseReason.Error`, since frames are lost. And once the far end's stream has been read to
its end, the seam sends nothing more.

**A failed send is not the end of the link** (#3111). It is often the first sign that the far end has said its last and
closed, and that last may still be unread. So the seam stops sending and reads on, until the link ends. What the app sends
meanwhile waits, and is not dropped behind its back. A link that has nothing to give for 1 s, or has not ended after 10 s, ends the seam with `CloseReason.Error`.
That holds for a link with no feature on too, and for one that nobody greeted. `GreetedLinkSeamTest` runs the whole suite
with `PACED` at both ends, at the host only and at the joiner only.

**A fabric calls `greeted`.** It is public, and takes the `Connection`, this end's id, the dispatcher, and the roles that
the loom names. It greets, and gives back the seam. So a fabric writes a `Connection` and a `Loom`, and no lifecycle, no
roster and no capability but its roles. `handshaking` is `greeted` with no feature offered, which is what plays an older end. `LinkSettings` has one setting that anybody can use, the limit on the greeting. An end
without a feature takes `CoreInternalApi`: only a test wants one.

**WebRTC.** `DataChannelConnection` is the link, and `WebRTCPeerLinkFactory` brings the
channel up and calls `greeted`. These answer for a transport that is not a stream:

- **The browser cannot be told to wait.** It hands each message to a callback, so `ArrivedMessages` keeps them all, in
  order. A paced far end is at most a window ahead. One that is not is cut 16 MiB ahead, also when the app never reads:
  the link says so itself, through `LossSignalled`, and not only at the end of its frames.
- **It takes every send.** So `send` never waits, and only `PACED` shows that the far end has stopped (#4526).
- **The browser says what this end may send, and not what the far end may.** Chrome names 256 KiB, and Firefox about 1 GiB. So
  each end says in its `Open` the largest frame it takes in: 16 MiB, or what it can send itself if that is more. The
  browser's own number limits a piece, and not a frame: two Chromes carry a frame of 16 MiB in pieces of 64 KiB (#3144).
- **It cannot answer a flush.** `bufferedAmount` says what has not left yet, and not what arrived. So the far end's reports answer.
- **ICE ends a link that it gave up on.** `failed` and `closed` go through `LossSignalled` too. The browser leaves the data
  channel open after `failed`, so nothing else would end the seam. A mesh hears `LossSignalled` as well, and lets that one link go. While ICE is `disconnected` the stall clock stands
  still, and 30 s of that end a paced link ([`link-stall.md`](link-stall.md)).
- **`Path.Watched` carries the reason, and "not known yet".** The browser reports ICE by a state with a name, and says
  nothing at first (#1712). A yes or no had no room for either.

**TCP and WebSocket between two peers.** `KtorClientLoom` and `KtorServerLoom` hand `greeted` a WebSocket session. `TcpLoom` dials or accepts, and hands `greeted` the framed socket. A WebSocket `send` never waits either, since Ktor queues every frame, unless the app gave that queue a limit. What is TCP's own:

- **An older or foreign end is served as before.** Its Hello has no flag, so there is no `Open`, and each body is one message.
  `TcpWireV1PeerTest` is such a program, in plain bytes. Nothing limits how long that end may take nothing.
- **There the end of the stream can hide.** With no feature on, the link reads ahead by a few hundred frames and then waits for the app. If the
  app stops with more than that unread, nobody sees that the far end has left. If it sends then, the send fails, and it has
  10 s to read the rest.
- **A close ends the stream, and the socket goes later** (#3111). Closed at once, it answers whatever the far end still sends
  with a reset. Ktor's read channel drops what its app has not read when a reset arrives, and a paced far end sends a report
  for what it reads. That cost about 1 % of small one-way transfers their last frames. So `close` shuts the output down, and
  a coroutine reads on and throws away until the far end closes too, for 10 s or 16 MiB at most. Our own last bytes get 60 s more to go out. An `abort` still cuts at once.
- **The greeting runs on the IO dispatcher.** Its limit runs on the caller's clock, and a test's virtual clock would jump past it
  while the socket is still at work.
- **A host's `weave` fails if somebody comes and says nothing.** Somebody who connects and says nothing costs it 10 s, and then it throws
  `HelloAbsentException`. Waiting for the first one to connect still has no limit. A joiner's limit starts when the bound
  socket takes its connection, so a host that weaves later than 10 s after that finds a joiner that has gone.

**`weave` returns once the two have met, or throws.** No WebRTC seam is ever `Weaving`. The greeting has as long as the data
channel had to open, 30 s by default, and a weave that fails closes its peer connection. `WebRTCConformanceTest` and the two
beside it run the suite with `PACED` at both ends and at one. `BrowserDataChannelTest` meets over two real peer connections.

### A mesh

**A mesh runs over the greeting and the features too.** `peerMesh` and `hubMesh` take this peer's id and nothing
from an earlier session. A mesh is made with no links, and takes one given at the start just as it takes one given later. Until a new link is open at both ends, nothing about the old one changes.

- **Of two links to one peer the greater `LinkRank` stays:** the one with the higher number, and then the smaller nonce.
  Both ends make it from what was said on the link, so both choose alike.
- **A link's number** is the later of the two that the ends said, and one more if either end has no link to the other that it trusts. So an end
  that has lost the peer, has started again, or doubts its link outranks every link from before, at the first dial. The far end need not have noticed
  anything. A dial over a link that nobody doubts gets the same number, and the nonce decides.
- **Whoever dials a peer that is still listed says so** (`addLink(connection, redialOf = peer)`) if it doubts the old link. Then the new
  link wins.
- **A first link can be replaced once by a dial that crosses it.** If one end had the first link and the other had not when they wrote the second `Open`s, the
  second link has the higher number. The peer stays listed, and no frame is lost if a round trip takes well under 2 s
  (`MeshConformanceSuite.twoFirstLinksThatCross`). On a slower link the 2 s of [`nw-send.md`](nw-send.md) can cut the replaced link, healthy as it is, with
  frames still on it.
- **A link's frames wait for the links that are still opening as the first of them comes.** The far end may have had one of those first, and written there.
  So the frames wait until each has opened or failed, for 2 s at most. [`nw-send.md`](nw-send.md#a-link-that-is-still-opening-may-have-been-first) has the
  rule. After the 2 s the loser's frames come late, as one run in their own order, and an answer can overtake them. A protocol that cannot bear
  that has to say so itself, for example with a number (#4855).
- **A link that was opening while its peer was let go is refused, unless it outranks the link that was lost.** This end said on it that it still had
  the other. The far end can rank it below the dead link, then, and leave it. The next dial says that the other is lost. A redial outranks the dead link
  if that is found dead while it greets.
- **A far end can name any number.** It stops at the highest and never wraps, and links with that number tie. That is a matter between those two ids, and ends
  when the liar's link does: a link that begins after that is let in without a comparison. So nobody can keep a peer out with it. Its number goes too: once a
  link is lost, an end says 0 in place of a number that no honest end can reach (`LinkRank.numberOnceLost`).
- **An `Open` with no link takes the place of a healthy one.** So does anybody whom the mesh lets in under a listed peer's id, at once.
  What prevents it is the `LinkAdmission`, which can bind an id to a principal. A link that it refuses moves neither the link
  in use nor its number.
- **The model** is [`link-rank/`](../superpowers/formal/link-rank/README.md). It has [two cases](../superpowers/formal/link-rank/README.md#what-one-more-dial-is-left-for) in
  which a dial can still lose to a dead link. The next one wins.
- **The link that loses is closed once both goodbyes are through and the far end has read what we sent there.** A close on the far
  end's goodbye alone could lose a frame of ours. [`nw-send.md`](nw-send.md) says when it is cut instead. The new link's frames wait
  until the app has all that arrived on the old one, and never for its close, which could wait behind a full queue.
- **One mesh runs links with different agreed sets.** A transport may have `PACED` by itself. None can have
  `REPLACEABLE`, which is a rule about two links, so a mesh refuses a link that says so.
- **Each peer has a queue of 4 MiB, and one writer.** `broadcast` returns once the frame is in every queue, and `sendTo` once the
  transport has it. The writer sends each frame on the link that is live by then, so the frames keep their order when a link is replaced.
  `flush` waits for the queues and `close` does not. [`nw-send.md`](nw-send.md#how-a-mesh-sends) has the rules.
- **Where the transport can't answer a flush, the far end's reports do.** `flush` waits until they name every piece of each frame whose
  `send` had returned before the call. Then the far end's kuilt has read them all, and nothing that a close does can lose one. The far end reports what its app
  makes room for, so an app that has stopped reading holds the flush up, until it reads on or the stall bound ends the link. Not every
  caller may wait for that. A heartbeat, an admission, a rejoin and `Quilter`'s anti-entropy ask only whether a frame has left this device, with
  `flushFromThisDevice`, and such a link then says `Unsupported` at once.
- **A dial that the far end does not let in fails.** `peerMesh` and the looms over it throw.
- **Of several links given at the start, each is read as it opens.** They are greeted at once, and the call returns when the last one
  has opened or failed. That can take the greeting's whole 10 s, where one far end is asleep. If the mesh read nothing until
  then, the others would hear no report for as long as their own 10 s stall limit, and let this end go. What the app has not read by then
  fills the inbox, as in any mesh: a peer that sends more than that waits, and its clock runs.
- **A link that does not open costs only itself,** whatever its far end did wrong. A far end with no Hello is most often
  asleep, and one with a bad Hello most often an old build. One such device must not keep an app out of its whole mesh. The
  call throws only if no link is left. A mesh logs nothing, so `peerMesh` and `hubMesh` take `onLinkNotOpened`, which names each such link and why.
- **An admission that throws fails the whole call,** since that is this end's own code and likely a bug. One that only runs
  out of a time limit of its own costs that link.

**A mesh lets a peer go as soon as its link has ended,** also while the app has no room for what came on it. The link's reader cannot say so then, since it
waits for the app. So the mesh asks the pacing under it, which goes on reading. The app still gets what had arrived, and the peer may come back meanwhile.
A `Connection` that no greeting paces is seen to end only once the app has read that far.

**`fabricMesh` is a mesh for a radio.** `:kuilt-nw` and `:kuilt-nearby` find and connect their peers by themselves. They give each connection to such a mesh
with `addLink`, and keep the discovery, the dialling, and when to dial again. The mesh does who is there, which of two links stays, order, slow
peers, and peers that come back. The fabric chooses what an empty room means (`EmptyRoster`, below), and speaks for itself in `capability`
through a `FabricStanding`.

**A dead link does not keep its peer out.** `MeshConformanceSuite.aLinkThatOneEndKnowsIsDead` stages it (#4543): one end knows that the link is dead and the other does
not, with the draw going each way and the other end silent or talking. The peer comes back on the seam it had, and then
on a new seam, since a client's seam ends with its link. A rig whose end does not say that it has lost the other fails. Each mesh harness says what its fabric does, and a declaration that is no longer true fails:

| Harness | Its answer |
|---|---|
| TCP, WebSocket, gossip, `MeshSeam` in memory, `:kuilt-nw` | lets the peer back, on the same seam and on a new one |
| `InMemoryLoom`, `CompositeLoom` | never has two links between the same two peers |
| Nearby | never has two links either: a host takes one joiner, and the session ends with its link. A session has two peers, too few for this suite, so `NearbyHostAcceptanceTest.aHostNeverHasTwoLinksToAPeerThatComesBack` holds it |
| `:kuilt-nw-sockets` | cannot kill a link at one end only, so nothing is checked |

`aLinkThatNeitherEndKnowsIsDead` stages the other case: nobody has noticed, and one end doubts the link and dials with `redialOf`. The new link
has to win whatever the draw, with neither end missing the other for a moment. Every mesh does that. `NwLoom` never dials with `redialOf` yet, so `:kuilt-nw` declares that it leaves
it to the draw. `aHealthyLinkThatIsDialledAgain` stages a wrong guess: the old link is fine, and one end redials it, or both at one
moment. Nothing may be lost or repeated, and both ends have to keep the same link. All of them do. `twoFirstLinksThatCross` asks the
same of two peers that meet for the first time.

`aFirstLinkThatLosesAndOpensLast` crosses them so that the link that carried the first frames opens last, and loses. The frames have to come in the order in which they were sent.

### A hub

**A `MuxServerLoom` does not choose by rank.** It gives each link a mesh of its own, so two links of one peer never meet in one.
A room writes to one link for each id, the one it last heard the peer on (`RoomHubSeam`). So a new
link takes over with its first frame, whatever its rank. A frame the old link had sent may be read after
that: it takes the place back only if that link is still alive (#4721). When that link then ends, the room
moves the peer to a link that joined later and is alive, and the peer never leaves (#4739). The room can do all this because the hub alone decides, while the two ends of a mesh have to choose alike. So its rooms and
the loom say `None` for `REPLACEABLE`. The rank decides
where links share a mesh: `hostedMesh`, `hostedOverlay`, and a mesh that an app makes itself. A client gets back in at its first dial at either, but for the
two cases above, where the next dial does it.

### Who is there

**A roster cannot lack its own peer.** `Seam.peers` is a flow of `Roster` (#4277), which is this peer and the `others`. No
fabric adds its own id, and a wrapper with another id than the seam under it makes a new `Roster` of the
`others`. The suites check that `peers.value.self` is `selfId`.

**One roster latch, `RosterGate`.** A seam that has ended must not name a peer again, though a transport's callback comes in
late (#2654). The roster and the end are one value, so a late change is refused, and whoever sees `Torn` finds the
roster empty. Its setting, `EmptyRoster`, is what an empty roster means:

| Setting | When nobody else is there | Used by |
|---|---|---|
| `SaysNothing` | nothing changes | a hub's mesh, `RoomHubSeam` |
| `Ends(reason)` | the seam is over when its last peer leaves, and not before anybody came | a peer mesh, which first [waits for frames that the app has still to read](nw-send.md#what-had-arrived-on-an-older-link-comes-first) |
| `Waits` | `Weaving` until somebody comes, and again when the last one leaves | `:kuilt-nw` |
| `WaitsThenEnds(reason)` | `Weaving` until somebody comes, and over when the last one leaves | `:kuilt-nearby`, where a host takes one joiner |

`TieredSeam` and `CompositeSeam` use its roster alone, since their state is that of what they wrap. `LinkSeam` needs none:
its roster changes once, at the end. No lexical guard asks for it. In text, a seam's roster looks like any other
set of peers.

### The tests

**What a loom declares picks what runs,** in `SeamConformanceSuite`. A harness that offers a feature at one end only
is a subclass of its own, as `TcpOnlyTheHostPacesConformanceTest` is. It switches the feature off with `LinkSettings.without`, which takes an opt-in, because an app that
switches off `PACED` gets the old fault back. A feature switched off is today's code, and not an old build: [*The floor*](#the-floor) has the tests for those.

| The loom says | Runs |
|---|---|
| `Shared` | the feature's own cases where both ends have it. Where only one has it, each frame still arrives once, in order, both ways. |
| `Native` | the same cases. No fabric here says it. |
| `None(why)` | nothing. The reason is printed in the capability matrix. |

Each case has a rig that fails it:

| Case | The rig |
|---|---|
| `PACED`: a slow reader is kept | a clock on each send, the rule before #4546 |
| `PACED`: a stopped reader is let go | a link that only claims to be paced |
| one end lacks a feature that the seam can do without | a host that tags its frames though the joiner never said that it reads the tag |
| `REPLACEABLE`: the cases of `MeshConformanceSuite` above | several, in `DeadLinkRigTest`: an end that does not say that it has lost the other, one that hears a frame twice, one that lets go first |

That a mesh refuses a far end without a feature it needs, and names it, is in `MeshLinkGreetingTest`. **`encrypted` has no case.** The suite cannot tap the wire. The proof is
a harness over a real encrypted link.

### The floor

**0.8 is the floor:** the first release whose links and rooms every later one has to be able to read, until a release that breaks that on purpose. Three things used to
break older builds, and all three are gone:

| Before 0.8 | Now |
|---|---|
| A mesh's first word named one version, and each end refused any other. | The Hello carries flags. An end ignores a bit that it does not know. |
| A joiner named one `ProtocolVersion`, and a host refused a number above its own. | A joiner states a range, and the host lets it in when the two ranges meet. |
| Versions raised the room's minimum when only something below the room had changed. | Only a change that an older member cannot ignore raises it. |

- **A room change is one that an older member can ignore.** Otherwise it raises the floor. So a room has no agreed version, and the number switches nothing on: it says what its holder
  understands. An old and a new member can hear each other through any host, and a new host has nothing to agree again.
- **`ProtocolVersion` still steps with each wire change.** A step turns nobody away.
- **The floor also covers what `Quilter` and Raft send through a room.** [`session.md`](session.md#the-floor-covers-quilter-and-raft-too) says
  what a change to each may be, and what signs [the range at admission](session.md#the-version-range-at-admission).
- **Tests run [a released build in a room with a newer one](session.md#the-released-build-in-a-room-with-a-newer-one),** with shared data and with a log. `LinkWireVectorsTest` and the
  committed wire formats hold the bytes.

### What breaks in 0.8

This is what the shared layer, the floor and the two changes to `Seam` that ship with them break, against v0.7.9. Everybody in a room updates together, this once. Some other parts of kuilt break as well, such as the JSON document
and lists. They are not in this list.

**On the wire:**

| What | An older build |
|---|---|
| a room | is refused by name. The protocol goes from 17 to 38, and 38 is the oldest that 0.8 speaks. |
| a link of a mesh, a hub, WebRTC, or WebSocket between two peers | is refused at the first frame |
| a link of `:kuilt-nw` or `:kuilt-nw-sockets` | the same |
| Nearby | the two do not find each other. The new one puts `.mesh` behind the app's service id, since an older one would list it under a garbled name. |
| TCP between two peers | still links. Its Hello has a flag that the older one ignores. |
| `Quilter`'s messages, Raft's, and what a cluster's servers relay | neither reads the other's. Raft's have new tags. Nothing checks a version between two servers, so **the servers of a cluster update together**. |

**In stored data:** Raft's log has a new format. 0.8 reads the old one, and v0.7.9 does not read the new one.

**In Kotlin,** if you:

- **write a `Seam` or a `Loom` of your own:** `Seam.flush`, `Seam.capability`, `Seam.arrivedFrom` and `Loom.capability()` are required. `TransportCapability` has five new required fields. `Seam.peers` is a flow of `Roster`, as below.
- **write a fabric:** `Connection.traits` and `Connection.abort` are required, and `maxFrameBytes` and the member `flush` are gone, since `traits` says both.
  `PeerIdentityRegistry` and `PeerIdentityRejectedException` are gone.
- **run a mesh:** `meshSeam` is gone. Use `peerMesh` or `hubMesh`. They take a `MeshLimits` in place of `drainBound` and `orderingHoldCapacity`, and `onEvent` in place of `onDisplacement`.
  `Mesh.addLink` used to return nothing. It returns an `AddedLink`, which can say that the peer is kept out for now, and it throws if the link does not open.
- **use Nearby:** `ChunkCodec` and `DecodedChunk` are gone. A `NearbyApi` of your own has to report `payloadLost`.
- **use `Quilter`:** its constructor takes the state's serializer, and `QuiltMessage` has no type parameter.
- **use Raft:** a `RaftStorage` of your own has to store `needs`, with each `LogEntry` and in `SnapshotMeta`. `RaftStorageConformanceSuite` checks it. A `RaftNode` of your own needs `needsUpdate` and
  `groupWaitsForUpdate`.
- **run the suites:** `SeamCapabilities` and `capabilityGaps()` are gone. `MeshConformanceSuite` asks for `deadLink()` and `stalledMember()`.

**Rosters.** `Seam.peers`, `GossipSeam.peers`, `ElectionLobby.peers` and `FaultySeam.peers` are flows of `Roster`. Code
that only reads one nearly always compiles as before, and a `Seam` of one's own changes the type there. **Everything
has to be compiled anew.** On the JVM an old `Seam` still links. Then it fails with a `ClassCastException` when a roster
is read, or, under a `MuxSeam`, shows up as a channel that is torn at once. Nobody has tried an old klib.

**What your app sees differently,** though it compiles:

- **Raft: `propose` fails at once with `LogNeedsUpdateException`** on a node that is too old for its own log, and `gameHost` throws it too. Ask the user for an update then.
  [`session.md`](session.md#raft-a-leader-that-is-too-old-for-its-own-log) has the rest.
- **Raft: a learner becomes a voter only once it has caught up.** `changeMembership` throws `VoterNotCaughtUpException` before that.
- **A dial that the far end does not let in throws** `LinkNotOpenedException`. A mesh used to hand back a seam that ended at once.
- **A host's `weave` over TCP throws after 10 s** if somebody connects and says nothing.
- **A slow reader is kept, and one that has stopped is let go after 10 s,** on every link here.

## Future

- **The first feature after the floor is likely #4481,** a number on every data frame, so that frames that come over two links are always in order.
  [*The features*](#the-features) says what it takes. #4855 is the first to want it.
- **`InMemoryLoom` has no queue for each peer** (#4513), so there a member that has stopped reading holds up a broadcast. So has a link from `identified` (#4526).
- **`GatedStateFlow` from #2752.** It changes `Seam.state`. It waited for the moves onto the shared layer, and those are done.
- **The suite has no pair of one `Native` and one `Shared` end,** and no mesh of three where one link lacks a feature. The first waits for a transport with a feature of
  its own, the second for a feature that a mesh can do without.

## Settled — don't reopen

**Ruled by @keddie, 2026-12-27:**

- **There is a compatibility floor, for links and rooms together,** from the first release with the greeting. Three things may raise it, each a breaking release
  and @keddie's call: a mesh that starts to need another feature, a room change that older members cannot
  ignore, and a second version of `Hello`. v0.7.9 speaks 17, and is below it.
- **What [*What breaks in 0.8*](#what-breaks-in-08) lists may break, in one minor release.** kuilt is 0.x and still being shaped.
- **#4277 (`Roster`) and #3048 (`SeamTorn`) go in that release,** since both change what a `Seam` is.
- **Ruled again 2026-12-29: an end says whether it has a link to the peer that it trusts, and nothing is kept for the next session.** This replaces three rulings of
  2026-12-27: that the loom keeps a drop count for each own peer id, that a seam which ends with a peer counts a drop, and that a mesh takes that memory as a
  required parameter. [The model](../superpowers/formal/link-rank/README.md) found that a dial could still lose to a dead link under the count.

**Carried over from earlier designs:**

- **[`SeamStateGate`](../superpowers/specs/2026-07-10-seam-terminal-lifecycle-design.md) stays,** and so does its rejection of one shared close routine.
- **[`TransportCapability`](../superpowers/specs/2026-07-18-transport-capability-api-design.md) is the one declaration.** That spec kept it apart from the suite's own flags.
- **"No byte in front of each frame"** (#387) holds only for a link with no feature on.

**Rejected:**

- **The two drop counts, added** (`ProtocolVersion` 23 to 32). Two ends that had let different numbers of others go could reach the same sum on a dead link and on the
  next one, so the nonce chose. A far end that had started again needed a second dial.
- **The later of two counts, one for each peer, and one more at each drop or redial.** It is closest to what was chosen, and still not enough. A link opens at
  the far end only and dies. The end that dialled it never had it, so it has no drop to count. Its next dial ties with the dead link.
- **Each link that opens counts, so the newest always wins.** Then every dial that a sighting sets off would replace a healthy link.
- **A second version of `Hello`, with everything in one frame.** It saves nw a crossing. It turns away every program
  written against `docs/tcp-wire.md`.
- **A list of typed, sized fields in `Open`, or a version number.** A length is something a peer can lie about, and
  the agreed set already says what is there.
- **A feature as a name in a list, with its code spread about.** The first draft of this page had that. #4481 would
  have touched about ten places.
- **Keeping the suite's `SeamCapabilities`, or a map of issue links, beside the declaration.** The two can disagree. A reason may
  name an issue.
- **Taking the hub's Hello into the greeting.** The link would claim what only the mux above it knows.
- **A joiner that tries again with a lower version.** The host's refusal is not signed and names its range only in a
  sentence, so anybody on the path could talk a joiner down.
- **`Seam.capability` with a default,** so that a `Seam` outside this repository goes on compiling. It would have broken every such `Seam` for one
  rare answer when only `reach` was in it. Now one member answers for everything, in a release that breaks them anyway.

## Open

- **Whether `PACED`'s report should name #4481's frame number,** as `link-stall.md` suggests. That changes a feature's
  bytes, so it would be a new bit.
