# Nearby Apple devices

Nearby iPhones and Macs find each other and connect directly — no server, and no
shared Wi-Fi network needed. Put a few devices in the same room, give them all
the same short code, and they start exchanging messages on their own.

That is the whole idea: a card game around a kitchen table, a shared drawing on
a train, two phones swapping notes on a walk. Nothing in the middle, nothing to
set up first.

The module is `kuilt-nw`, and it is the Apple fabric to reach for.

## Starting a session

One device hosts, the others join. Everybody needs the same **code** ahead of
time — shared through a QR image, a spoken word, a chat message, anything
outside this fabric.

```kotlin
// On the device that opens the session:
val seam = nwHost(Pattern(sessionName = "kitchen-game", roomKey = code), "_kuilt._tcp")

// On a device joining it, given the same code out of band:
val seam = nwJoin(NwTag("kitchen-game", peerKey = myId, roomKey = code), "_kuilt._tcp")
```

Both calls return once the first peer is reached, and both return an ordinary
[`Seam`](contract.md) — so everything above it is unchanged. `Quilter`, Raft,
`kuilt-session`, your own app code: none of them know which fabric they are
sitting on.

The second argument is a Bonjour service type, the name devices advertise
themselves under on the local network. Pick one for your app and use it
everywhere.

## The code is a password, not a label

This is the one thing to know before writing any code against this fabric.

On most fabrics a room key is just a name used to keep two sessions apart. Here
it is the **secret that encrypts the session**. It never travels over the air —
each device runs it through a key derivation function and uses the result to
secure every link — so:

- Anyone who has the code can join and read the traffic. Anyone who doesn't
  cannot connect at all.
- It is **required**. `nwHost` and `nwJoin` throw `IllegalArgumentException` on a
  `null` `roomKey`, immediately, before touching the network. There is no such
  thing as an open session here.
- Two groups in the same room using the same service type but different codes
  can never merge, because they never agree on a key.

Use a high-entropy code where you can — one generated at random and carried in a
QR code or a link. A short code somebody types is guessable offline by anyone who
captured a single handshake.

## Every device does the same thing

There is no host/joiner asymmetry underneath. On every device the fabric
advertises itself, browses for others, and dials everything it finds. Each pair
of devices therefore dials *both* ways at once; the fabric notices the two
connections are the same logical link and folds them into one, with both sides
picking the same survivor.

The result is a full mesh: every device holds a direct link to every other one.
For lobby-sized sessions that is a handful of connections and costs nothing.

To show who is nearby before anyone commits, browse without joining. This needs
no room code, and other devices do not see you because of it:

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#whoIsNearby -->
```kotlin
val nearby = discoveryRoster(listOf(appleNwDiscoverySource("_kuilt._tcp")), scope)
// A device that is advertising sees itself, so leave it out of its own list.
return nearby.map { peers -> peers.filter { it.peerKey != selfId.value } }
```

The list is for display only. Choose a host after connecting, never from here.
Once phones are connected, [`LeasedPresence`](presence.md) lists who is here, with a name or any small value from each.

Once you are hosting or joining, the loom keeps its own list of the devices it has found:

```kotlin
val loom = appleNwLoom(serviceType = "_kuilt._tcp", roomKey = code)
loom.visiblePeers.collect { found -> render(found) }
```

`appleNwLoom` replaced the older `MultipeerPeerLinkFactory`, and `NwRoomHost`
replaced `MultipeerRoomHost`, when their module was removed.

## Keep reading, and flush before you close

Each device keeps a queue for every other one, so `broadcast` returns before the
message has left. `sendTo` returns once the network has taken the whole message.
Two things follow.

- **Keep collecting `incoming`.** If your app stops, its buffers fill, and to the
  others it looks like a phone that has gone away. After about 10 seconds they drop
  it. It may come back at once, but if it stops again soon, they keep it out for a
  while. Hand slow work to another coroutine.
- **Call `flush` between a last message and `close`.** `close` throws away what is
  still queued, and can lose what is on its way. `flush(timeout)` waits until every
  other device has taken your messages in, and answers `Drained`. That is a round trip
  and up to 0.1 seconds more, or longer when an app over there has stopped reading. It
  doesn't say that the app has seen the message. If you need to know that, have the
  other side answer it. `Room.leave` flushes its own goodbye.

## When a phone sleeps and wakes

A phone that was locked or out of range comes back by itself. The others drop it while it is away and go on dialling
it, and it joins them again on the first connection that works, even if it had not noticed that the old one was dead.
What was sent while it was away is not sent again, so have your app catch it up: [CRDTs](crdt-overview.md) do that for you.

Update every device in a room together. Two versions of kuilt whose protocols differ do not connect.

## When your app computes hard

A search for the best move can keep every core of a phone busy for seconds. kuilt still tells the others that this phone is there,
if you called `host` or `join` from `Dispatchers.Default`. Let your own work suspend or yield now and then. If it never
does, what the others send is not read, and they drop this phone.

With a dispatcher of your own, that is up to you. `Dispatchers.Default.limitedParallelism(n)` counts as your own. Check that
`delay(100)` on it resumes within 1.1 seconds under your heaviest load. If it takes much longer, the others may drop the phone.

## What your app has to declare

iOS and macOS gate local-network and Bonjour access behind two `Info.plist`
keys, which the *app* supplies — a library cannot set them for you:

- `NSLocalNetworkUsageDescription` — the reason string shown in the iOS Local
  Network permission prompt.
- `NSBonjourServices` — every service type you advertise or browse, e.g.
  `<string>_kuilt._tcp</string>`.

Without them the system blocks discovery silently, and you will see nothing at
all rather than an error.

## Running it from a Mac desktop app

The fabric is not phones-only. A Mac app on the JVM can join the same rooms as
an iPhone, with the same line of code: `appleNwLoom(serviceType, roomKey)`
exists on the JVM too. Ask the loom whether it can run before you use it:

<!-- verbatim from kuilt-nw/src/commonSamples/kotlin/us/tractat/kuilt/nw/samples/NwLoomSamples.kt#electOneLobbyOnDesktopAndPhone -->
```kotlin
val loom = appleNwLoom("_kuilt._tcp", roomCode)
if (loom.availability() is FabricAvailability.Unavailable) return null
return roomFactoryOver(loom).electLobby(Pattern("quick-play", roomKey = roomCode), priority = 0)
```

Underneath, the JVM loom drives a bundled native library (`libkuilt.dylib`)
that runs the same Network.framework code the phone does.

`appleNwLoom` works on Apple-silicon macOS and nowhere else. On any other JVM — Linux,
Windows, Intel Macs — you still get a loom, but its `availability()` reports
`Unavailable` with the reason, and hosting or joining on it fails fast with an
`IllegalStateException`. Windows and Linux have a loom of their own, next.

When the app is done with the fabric, leave the room and then call `close()` on
the loom. That shuts the native library's side down at once, or as soon as a
call into it finishes, rather than whenever the garbage collector gets to it.
A lobby still waiting for its first peer stops waiting and fails straight away.

## Running it from Windows or Linux

A PC can sit down at the same table. Add `kuilt-nw-sockets` and call `desktopNwLoom`
where the phone calls `appleNwLoom`. The service type and the code are the same:

<!-- verbatim from kuilt-nw-sockets/src/commonSamples/kotlin/us/tractat/kuilt/nw/sockets/samples/DesktopNwSamples.kt#meetIPhonesFromADesktop -->
```kotlin
val seam = loom.host(Pattern("quick-play", roomKey = roomCode)) // returns once somebody is there
```

Two things are different from a phone:

- **They must share a network.** Phones can meet over radio alone. A PC meets
  them on the Wi-Fi they are both on, and guest networks often keep devices apart.
- **The PC cannot tell whether it can be found.** A firewall that drops the traffic
  says nothing. So `availability()` answers `Unknown`, and the way to find out is to
  try. If nobody turns up in time, offer the WebSocket fabric.

To list who is nearby without joining, use `desktopNwDiscoverySource`. Close the loom
when the app is done with it.

## Running it from Android

An Android phone joins the same way. Add `kuilt-nw-sockets` and call `androidNwLoom`
with your app's context, the service type and the code. From there it is the same
session as on an iPhone:

<!-- verbatim from kuilt-nw-sockets/src/commonSamples/kotlin/us/tractat/kuilt/nw/sockets/samples/AndroidNwSamples.kt#meetIPhonesFromAnAndroidPhone -->
```kotlin
val seam = loom.host(Pattern("quick-play", roomKey = roomCode)) // returns once somebody is there
```

Three things to know:

- **They must share a Wi-Fi network.** iPhones can meet over radio alone, and an
  Android phone cannot. As on a PC, `availability()` answers `Unknown`.
- **Android 17 asks the person first.** If your app targets API 37 or later, declare
  `ACCESS_LOCAL_NETWORK` in its manifest and request it before you host or join.
  Without it nobody is found, and nothing says so. An app that targets an earlier
  version should leave it out.
- **Stay on screen while you look.** Android lets only the app in front hear the others.

`androidNwDiscoverySource` lists who is nearby. Close the loom here too.

## When two devices see each other but never connect

Both phones are in the lobby, the signal is strong, and no session ever forms.
Nothing crashes and nothing is logged as an error, because from each device's
point of view it is simply still trying.

Start with the `nw.loom.formation-stuck` log line. A device that can see somebody
and has not connected writes one `WARN` line carrying its whole formation state:
what it is advertising, which peers it can see, which it has stopped dialling and
why, which it is still dialling and how hard, and every live link. It fires
partway to the connection timeout, again on the timeout, and then on a widening
schedule for as long as the session stays unformed — so a wedged device writes a
trail and an idle one with nobody around writes nothing.

`NwLoom.dumpFormationState()` returns the same text on demand, which is useful
from your own "still connecting…" timeout or a crash report.

Read the trail on **both** devices, not one. The rest of the log vocabulary, and
what each line settles, is in `kuilt-nw`'s module reference.

## What it replaces

`kuilt-multipeer` wrapped Apple's Multipeer Connectivity. Apple has deprecated
that framework, and its peer-to-peer data path regressed on recent iOS releases
in exactly the case it existed for — two phones with no Wi-Fi router between
them. `kuilt-nw` replaced it, and the old module is gone.

Both ride the same radio, so this removes one known, fixable failure mode rather
than promising a bulletproof link. Range is short and unspecified, and a device
can still fail to reach a peer for reasons no library can route around. Design
for a session that sometimes does not form.

→ [Connections](fabrics.md) · [The contract](contract.md)
