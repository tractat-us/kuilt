# Module kuilt-tcp

A raw-TCP fabric — the headline of the pluggable fabric kit.

## What it provides

`TcpLoom` is a `Loom` backed by a Ktor TCP socket. It shows how few lines a
stream transport needs to become a kuilt fabric: obtain a connected socket, adapt
it to a `Connection` with `tcpConnection` (Ktor channels → kotlinx-io `Source`/`Sink` →
`:kuilt-stream`'s `framed()`), then hand that to `:kuilt-core`'s `greeted` to
negotiate identity in-band and yield a 2-peer `Seam`.

- `tcpLoomHost(serverSocket, selector, …)` — `weave(Rendezvous.New)` accepts one
  connection on a pre-bound `ServerSocket`.
- `tcpLoomJoin(selector, …)` — `weave(Rendezvous.Existing(TcpAddress))` dials the address.

Those two are the consumer surface, in the argument order every kuilt fabric factory
shares: the fabric's own required arguments first, then the universal knobs. The
constructors they wrap — `TcpLoom.host` / `TcpLoom.join` — are unchanged and remain the
surface for dependency injection and tests.

Splitting host from join at construction is irreducible here: a host needs a bound
`ServerSocket` a joiner has no use for.

One knob other fabrics' factories take is **deliberately absent**, because this one
cannot honour it and an argument that is accepted and then ignored is worse than one
that does not exist:

- **`weaveTimeout`** — `weave` bounds neither `accept()` nor `connect()`, and a host that
  waits indefinitely for its first joiner is the intended behaviour here. Once somebody has
  connected, they have 10 s to say who they are.

The 10 s count for a joiner too. A bound socket takes its connection before the host's app weaves. So weave within
10 s of telling anyone the address, or `join` throws `HelloAbsentException`. The host's next `weave` may then
get that dead connection and throw `LinkNotOpenedException`. Each can simply try again.

`TcpAddress(host, port)` is the `Tag` a joiner resolves.

## A slow friend and a frozen one

A slow phone stays in the session, and the sender waits for it. A frozen one is let go after 10 s.
Both ends have to run a kuilt that can do this, and each says so in its first frame. With an older kuilt
at the far end, or a program in another language that does not ask for it, the two talk as before, and
nothing limits how long a frozen end is waited for. `docs/tcp-wire.md` in the repository has every byte of both.

When the far end leaves, your app can still read the messages that had arrived, up to the 256 that the seam keeps. With
more than that, the seam waits for your app to take some, and ends with an error once it has taken none for 10 s.
With an older far end there can be more than your app has been given. If a send fails then, your app has 10 s to read the rest.

`close` returns at once. The socket itself stays open in the background until the far end closes too, so that nothing you
sent is lost if the far end was still sending. It waits until the far end has been silent for 10 s, and for 60 s at most.
Then a far end that has not read everything gets 60 s more. So a frozen far end can hold a socket for a minute or two.

## Real IO, real clock

TCP is real-network IO with no virtual clock. The seam's read/write loops run on a
real production dispatcher; the seam is thread-safe via atomics/locks, so that
dispatcher is the **scheduler**, not a mutex. Blocking socket reads and writes are pinned to
an IO dispatcher, so the scheduling dispatcher never blocks on the wire.

`weave` guards against accidental virtual-time construction: building the seam
under a `kotlinx.coroutines.test.TestDispatcher` fails loudly — under virtual time
the blocking socket IO would never advance, deadlocking the test silently. For
virtual-time tests, use an in-memory `connectionPair()`-backed seam instead.

## Beyond Ktor

The adapter generalises to any byte-stream RPC. `ProprietaryRpcExampleTest` weaves
a `Seam` over a plain `java.net.Socket` with the same `framed()` + `greeted`
bridge, and `TcpClusterExampleTest` stands up a 3-peer cluster over loopback via
`meshSeam` + `addLink`.

## Targets

`jvmAndAndroidMain` only — the Ktor TCP socket and blocking-IO adapters are
JVM/Android. The pure-Kotlin framing in `:kuilt-stream` is multiplatform; the TCP
binding here is not.
