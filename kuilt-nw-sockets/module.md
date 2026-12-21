# Module kuilt-nw-sockets

An encrypted link over ordinary sockets that Apple's Network.framework accepts, for the JVM and
Android.

`:kuilt-nw` lets nearby devices find each other and connect directly, but only where Apple's
Network.framework exists. What that framework puts on the network is standard: TCP, and TLS 1.2 with a
key both sides already hold. This module speaks the same thing from Android, Windows or Linux.

**There is nothing here for an app to call yet.** Everything is `internal`. An `NwLoom` runs over these
sockets and shares a session with one over Network.framework. But nothing here can find a peer: that part
is plugged in from outside, and only the tests have one so far.

## What it provides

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

## Why a separate module

The JDK has no support for a TLS pre-shared key and Android has deprecated its own, so this uses
BouncyCastle's TLS. An app that runs only on Apple devices has no use for that library, so `:kuilt-nw`
does not depend on this module.

BouncyCastle's three jars each contain `META-INF/versions/9/OSGI-INF/MANIFEST.MF`. An Android app may
need to exclude that path under `packaging.resources` for its build to merge them.

## Targets

JVM and Android.
