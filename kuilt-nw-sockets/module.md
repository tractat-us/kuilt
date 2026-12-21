# Module kuilt-nw-sockets

An encrypted link over ordinary sockets that Apple's Network.framework accepts, for the JVM and
Android.

`:kuilt-nw` lets nearby devices find each other and connect directly, but only where Apple's
Network.framework exists. What that framework puts on the network is standard: TCP, and TLS 1.2 with a
key both sides already hold. This module speaks the same thing from Android, Windows or Linux.

**There is nothing here for an app to call yet.** Everything is `internal`. The module holds the link
and nothing above it: no peer discovery, no framing, no `Loom`.

## What it provides

- `PskSockets.dial` connects to a peer, and `PskSockets.serve` accepts peers on a socket you bound. Both
  give a `PskSocketLink`, which sends and receives raw bytes.
- One cipher suite, `TLS_PSK_WITH_AES_128_GCM_SHA256`, at TLS 1.2. A peer that offers anything else is
  refused, and nothing is sent unencrypted.
- The key and its identity come from `:kuilt-nw`'s derivation, so one room key gives an iPhone and an
  Android phone the same TLS key.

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
