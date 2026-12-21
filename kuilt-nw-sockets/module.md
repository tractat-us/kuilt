# Module kuilt-nw-sockets

Puts a Windows or Linux desktop in the same room as the iPhones on its Wi-Fi.

`:kuilt-nw` lets nearby devices find each other and connect directly, but only where Apple's
Network.framework exists. What that framework puts on the network is standard: Bonjour to be found, TCP,
and TLS 1.2 with a key both sides already hold. This module speaks the same thing without it.

## What an app calls

On the JVM:

- `desktopNwLoom(serviceType, roomKey)` is the loom, as `appleNwLoom` is on Apple's devices. Peers with the
  same service type and room key end up in one session.
- `desktopNwDiscoverySource(serviceType)` only lists who is nearby. It needs no room key, and nobody sees you.

On a Mac use `appleNwLoom` from `:kuilt-nw` instead. It also reaches phones that are not on the Mac's Wi-Fi.

**Android has nothing to call yet.** The sockets work there, but nothing on Android can find a peer.

## What it needs from the network

- **One local network that passes multicast.** Phones find each other over radio alone. A desktop has to be on
  the same Wi-Fi. Guest networks often keep their devices apart.
- **A firewall that lets the app receive.** UDP port 5353 is how peers are found. A TCP port the system picks
  is how they connect.
- **IPv4.** Peers are looked for on every IPv4 network the computer has. IPv6 addresses found that way are
  dialled as well.

When one of these is missing nothing reports an error: nobody is found. So `availability()` answers
`Unknown` and says why. It never answers `Available`.

## How peers are found

- **Every network counts as one.** A laptop can be on Wi-Fi and a cable at once, and have container networks
  besides. A peer seen on two is one peer, with the addresses of both. It is lost when the last one loses it.
- **Changing networks is noticed within seconds.** The computer is advertised and listed again in about 20
  seconds. A session it was in comes back by itself, but [can take longer](https://github.com/tractat-us/kuilt/issues/4372).
- **A taken name is altered.** If somebody on the network already has this peer's name, it is published as
  `name (2)`. That is logged and does no harm: peers know each other by an id beside the name.
- **What strangers see** is the service type, the peer's id, its addresses and its port. The room key is never
  published, nor is anything made from it.
- **A killed process stays listed**, for up to an hour, on devices that had seen it. Closing the loom says
  goodbye first.
- **A phone that falls silent** stays listed here for up to two minutes. One that comes back, or comes back on
  another port, is seen within a second of saying so.
- **Strangers can get in the way.** Anybody on the network can announce anything under any name. A record that
  makes no sense is skipped. Made-up names are asked about eight at a time, and at most four addresses of each
  kind are kept for one peer. Somebody determined can still fill the list with names, delay a real peer, or
  claim its name. They cannot join without the room key.

## Inside

Everything else is `internal`.

- `MdnsDiscovery` does the finding, with one JmDNS for each network.
- `socketNwLoom` builds an `NwLoom` over sockets. Framing, membership and redialling are `:kuilt-nw`'s own.
- `SocketNwApi` is the binding under it: listening, dialling, sending and receiving, as `NwApi` asks.
- `PeerDiscovery` is where peer finding plugs in. It publishes a name, a port and a peer id, and reports who
  comes and goes. The room key is not among them, nor is anything made from it.
- `PskSockets.dial` connects to a peer, and `PskSockets.serve` accepts peers on a socket you bound. Both
  give a `PskSocketLink`, which sends and receives raw bytes.
- One cipher suite, `TLS_PSK_WITH_AES_128_GCM_SHA256`, at TLS 1.2. A peer that offers anything else is
  refused, and nothing is sent unencrypted.
- The key and its identity come from `:kuilt-nw`'s derivation, so one room key gives an iPhone and an
  Android phone the same TLS key.

## How the binding behaves

- **Every address is tried.** A laptop often has several and only some work. The next one starts after a
  quarter of a second, or as soon as one fails. The first to finish its handshake is kept, and the rest are
  closed.
- **A slow reader slows its sender.** Received bytes are never dropped and never pile up here. The next read
  waits until the last bytes are taken.
- **Strangers are limited.** Until its handshake is done, a connection has proved nothing. At most 64 such
  connections are held at once, and 8 from one address. More are closed on arrival. One device with many
  addresses, which IPv6 allows, can still take all 64 and keep new peers out while it goes on.
- **One stalled peer can hold up a broadcast.** `NwLoom` sends to its peers in turn, and a send waits for a
  peer that has stopped reading.
- **Leaving is noticed at different speeds.** This side sees a peer leave within milliseconds.
  Network.framework takes about 2.9 seconds, whichever kind of peer left.

## How a link behaves

- **No thread per connection.** Sockets are asynchronous, and the TLS code never does IO. A peer that
  connects and says nothing costs a descriptor until its time runs out, and delays nobody.
- **Cancelling closes.** Cancelling a dial, a send or a receive closes the socket. A TLS stream stopped in
  the middle cannot be picked up again.
- **An end differs from a cut.** After a goodbye from either side, `receive` returns `null`. A connection
  that stops without one throws, because bytes may be missing.
- **Bytes that fail their check end the link.** What arrived intact before them is delivered first, and
  every later `receive` throws.
- **A vanished peer is not noticed.** The link stays open until a send fails. Liveness belongs above it.
  What is noticed is this computer leaving the network the link runs on.

## Why a separate module

The JDK has no support for a TLS pre-shared key and Android has deprecated its own, so this uses
BouncyCastle's TLS. An app that runs only on Apple devices has no use for that library, so `:kuilt-nw`
does not depend on this module.

BouncyCastle's three jars each contain `META-INF/versions/9/OSGI-INF/MANIFEST.MF`. An Android app may
need to exclude that path under `packaging.resources` for its build to merge them.

## Trying it beside an iPhone

`./gradlew :kuilt-nw-sockets:desktopCheck` fills `kuilt-nw-sockets/build/desktop-check` with everything a
computer with Java 17 or later needs. Copy the folder there and run this beside it, with the service type and
room key the phone's app uses:

```
java -cp "desktop-check/*" us.tractat.kuilt.nw.sockets.DesktopNwCheckKt _kuilt._tcp room-code
```

It lists the networks it looks on, whoever is nearby, and what happens to the session. Enter ends it.

`-Pmdns.multicast.tests=true` runs `DesktopBonjourTest`, which meets Apple's own loom on one Mac. macOS has to
allow the app that starts Gradle to use the local network.

## Targets

JVM and Android. Finding peers is on the JVM only.
