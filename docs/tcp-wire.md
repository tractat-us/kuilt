# The TCP wire, byte by byte

> **In one sentence.** Two programs connect over a plain TCP socket, each says
> who it is, and then they pass messages back and forth. This page lists every
> byte they send, so a program written in any language can join in.

kuilt's TCP fabric sends very little. Each message goes out with its length in
front. The first message from each side is a short greeting carrying that side's
name. That is all a program has to do: no headers, no keep-alive, no goodbye. Two
programs that both want it can also tell each other how much they have taken, so
that a slow one is waited for and a frozen one is not. Can another language talk to
kuilt over TCP? Yes, and the rest of this page is the recipe.

The rest is a contract for implementers. It is exact at the byte level and is
backed by golden vectors that kuilt's own build checks.

| | |
|---|---|
| **Wire version** | 1 |
| **Golden vectors** | [`kuilt-stream/wire/tcp-wire-v1.vectors.json`](../kuilt-stream/wire/tcp-wire-v1.vectors.json), and for a paced link [`tcp-wire-v1-paced.vectors.json`](../kuilt-stream/wire/tcp-wire-v1-paced.vectors.json) |
| **Drift tests** | `TcpWireVectorsTest` and `TcpWirePacedVectorsTest` in `:kuilt-stream`, run by `./gradlew check` on every target; `TcpWireV1PeerTest` in `:kuilt-tcp`, which is a program written from this page |
| **kuilt code** | `framed()` in `:kuilt-stream`, then `greeted()` in `:kuilt-core`; `TcpLoom` in `:kuilt-tcp` joins the two |

The key words MUST, MUST NOT, SHOULD and MAY are used as in RFC 2119.

## Conventions

- Integers are **unsigned and big-endian** (network byte order): `u8`, `u16`
  and `u32` are 1, 2 and 4 bytes wide.
- Byte strings are written in lowercase hex, two digits per byte.
- A *peer* is one end of the connection. The two peers are symmetric. Whichever
  side dialled and whichever side accepted, both follow exactly the same rules.

## 1. Frames

The TCP byte stream is a sequence of **frames**. A frame is a length and then
that many bytes:

| Bytes | Field |
|---|---|
| 4 | `len`, `u32` |
| `len` | the frame body |

There is no other header, no checksum, no type byte and no padding. A data
frame's body may be empty: `00000000` is a complete frame with zero bytes of
body. (A Hello may not be empty; see section 2.)

**The frame ceiling.** The frame ceiling is local receive policy, not negotiated
and not on the wire. The default is 16 MiB. A receiver MUST refuse a length above
its ceiling before allocating, then close. A sender cannot learn the peer's
ceiling, so a frame that fits the sender's ceiling but not the receiver's shows
the sender success followed by a torn seam.

kuilt's default is `DEFAULT_MAX_FRAME_SIZE`, 16,777,216 bytes, inclusive: a body
of exactly that length is accepted. `TcpLoom` always uses the default. Read the
length prefix as unsigned, so `80000000` and `ffffffff` are over the ceiling,
not negative.

A receiver talking to a kuilt peer MUST accept every length up to and including
16,777,216, because a kuilt sender may send any of them. A ceiling MUST NOT be
below 9 + 65,535, the largest possible Hello.

## 2. The Hello

The first frame each peer sends is its **Hello**. Its body names the peer:

| Bytes | Field | Value |
|---|---|---|
| 4 | magic | `6b 75 69 6c` (ASCII `kuil`) |
| 1 | version | `u8`, `01` |
| 2 | flags | `u16`, `0000` from a sender that asks for nothing |
| 2 | `idLen` | `u16`, the id's length **in bytes**, 1 to 65,535 |
| `idLen` | id | the peer id, UTF-8 |

The first four fields form a **9-byte header**, so a Hello is always exactly
`9 + idLen` bytes. The fixture's `helloLayout` lists these fields in order, and
the drift test composes every Hello vector from that table.

**Flags.** Each bit asks for one optional capability. A capability is on only when
**both** Hellos carry its bit, so a peer that ignores a bit never has that
capability switched on. A sender that asks for none sends `0000`, and everything in
sections 1 to 7 then holds as it stands. A receiver MUST ignore bits it does not know,
so a Hello with flags `8000` or `ffff` is accepted. A sender MUST NOT set a bit that
it does not know.

| Bit | Capability | |
|---|---|---|
| `0001` | paced | Section 8. `TcpLoom` sets it. |
| `0002` | | kuilt's meshes use it on links of their own. Do not set it on a session of two. |

**The id.** The id is a non-empty, well-formed UTF-8 string, as Unicode §3.9
defines it. `idLen` counts bytes, not characters: the four-character id `Zoë🧵`
is eight bytes long. **Identity is byte equality.** Nothing is normalised, so two
ids that differ only in Unicode normalisation form are two different peers. A
string holding a lone surrogate has no UTF-8 form at all. Encoding one is the
sender's error, and kuilt refuses to send it.

For the id `alice`, the vector reads:

<!-- verbatim from kuilt-stream/src/commonTest/kotlin/us/tractat/kuilt/stream/TcpWireV1Vectors.kt -->
```json
    {
      "name": "hello-ascii",
      "note": "PeerId 'alice'. Body = magic 6b75696c, version 01, flags 0000, idLen 0005, id.",
      "peerId": "alice",
      "body": "6b75696c0100000005616c696365",
      "frame": "0000000e6b75696c0100000005616c696365"
    },
```

### Checking a received Hello

A receiver checks a Hello body in this order. It stops at the first failure and
refuses the Hello with the error named in that row. The order is part of the
contract, because one malformed body can fail several checks at once.

| # | Check | Refusal | kuilt throws |
|---|---|---|---|
| 1 | Every byte present among the first four equals the magic. Compare only the bytes that arrived. | `bad-magic` | `HelloBadMagicException` |
| 2 | The body has at least 5 bytes (magic and version). | `truncated` | `HelloTruncatedException` |
| 3 | The version byte is `01`. | `unsupported-version` | `HelloUnsupportedVersionException` |
| 4 | The body has at least 9 bytes (the whole header). | `truncated` | `HelloTruncatedException` |
| 5 | `idLen` equals the body length minus 9. Bytes beyond the id are an error too. | `id-length-mismatch` | `HelloIdLengthMismatchException` |
| 6 | `idLen` is not zero. | `empty-id` | `HelloEmptyIdException` |
| 7 | The id bytes are well-formed UTF-8. An overlong form, an encoded surrogate, a code point past U+10FFFF, a stray continuation byte and a cut-off sequence all fail. Never substitute U+FFFD. | `invalid-utf8` | `HelloInvalidUtf8Exception` |

The flags field is never checked. Check 1 is why the pre-v1 greeting is refused.
That greeting was the bare UTF-8 id, such as `616c696365` for `alice`, and it
fails the magic test. A pre-v1 id that happens to begin with `kuil` passes check 1
and is refused at check 3, because its fifth byte is a letter and not `01`.

Strict UTF-8 matters because ids are identities. If two different byte strings
could decode to one id, two peers could share a name.

## 3. The handshake

Each peer, as soon as the TCP connection is open:

1. **MUST send its own Hello immediately, before reading anything.** If both
   sides read first, each waits for the other forever. Sending first is safe for
   any Hello that fits the platform's socket buffers, because then both sides can
   write theirs without either one reading. The `u16` id cap bounds a Hello at
   9 + 65,535 bytes, which keeps that within reach. Keep ids short all the same:
   kuilt's own are 36-byte UUIDs.
2. Reads the other side's first frame and checks it as a Hello (section 2).
3. **MUST refuse a Hello whose id equals its own.** That is a self-connection:
   the peer has dialled itself. Both ends refuse it. It is not a format error,
   since the Hello itself is valid.
4. Once the other side's Hello is accepted, the connection is established, and
   every later frame in either direction is a data frame.

A peer whose own flags are `0000` **MAY** send data frames right after its own
Hello, without waiting for the other side's. The receiver **MUST** accept them. A
peer that set a flag **MUST NOT**: until it has read the other Hello it does not
know what its next frame has to look like. kuilt always waits for the other Hello
before it sends data, and accepts data that arrives right behind one.

A connection that ends before a Hello arrives is a refused handshake. So is one on
which nothing arrives: kuilt waits 10 seconds for the other Hello, and closes.

With no capability on, there is no acknowledgement and no third message. Each side
learns the other's name from one frame, and that is the whole handshake. With `paced`
on, one more frame goes each way (section 8).

## 4. Data frames

After the handshake, and with no capability on, **each frame body is one message, verbatim**. kuilt adds no
envelope, type byte, sequence number or sender field. The sender is the peer at
the other end of the socket. Message boundaries are frame boundaries, and an
empty message is an empty frame. Frames are delivered in order, because TCP
delivers them in order.

## 5. Closing

A peer ends the session by closing its side of the TCP connection (FIN) right
after the last byte of a complete frame. That is version 1's only graceful way
to leave. Version 1 has **no goodbye message and no heartbeat**. A peer that needs to
notice a silent partner does so above the wire, or with TCP keep-alive. A paced link
notices a partner that takes nothing, once there is something for it to take.

- **EOF at a frame boundary** is a clean close. Every complete frame before it
  is delivered.
- **EOF anywhere else is a truncated stream**, which is an error. That covers EOF
  inside a frame body and EOF after one to three bytes of a length prefix. The
  partial frame MUST NOT be delivered, and the stream MUST NOT be reported as a
  clean close. kuilt's `framed()` raises an `EOFException` for both.
- **EOF before any Hello** is a refused handshake (section 6).

EOF from the peer ends the session in both directions: the receiver MUST stop
sending and SHOULD close its side. Version 1 has no half-open session.

**Shut down your output, and read on until the other peer's EOF.** What it sent before it saw your EOF is still on its way,
and you throw it away. Do not close the whole socket yet: a peer that sends to a closed socket gets a reset, and may then
lose the last frames you sent it, although they had arrived. This changes no byte on the wire. So that a peer that never
closes cannot hold the socket, kuilt closes it once nothing has come for 10 seconds, or after 60 seconds in all, or after
16 MiB. What that side has not read by then gets 60 seconds more, and is then dropped. Older kuilts close at once. With one
of them, read before you send.

kuilt sends nothing more once it has read to the EOF. Frames still queued are
dropped, not flushed: a peer that has stopped reading would never take them. kuilt
keeps 256 unread messages for its application, unless the application chose another number.
Once every message that arrived is there or has been read, it closes its own side and tears
its seam down. The application can still read what is kept, and does not have to close the seam
first. How the seam ends says what happened:

| What happened | `CloseReason` |
|---|---|
| a clean close | `RemoteRequested` |
| a truncated stream | `Error`, which carries the `EOFException` |
| more messages are left than are kept, and the application takes none for 10 seconds | `Error`, since those past the kept ones are lost |

On a link that is not paced, kuilt reads a few hundred messages past those, and then no further
until the application takes some. An EOF behind them is not seen before that. If a send fails in
the meantime, kuilt sends nothing more, and the application has 10 seconds to read up to the EOF. If it does not get
there, the seam ends with `Error`, and the messages past the kept ones are lost.

## 6. Refusals

On any refusal, a peer closes the transport and sends nothing more. There is no
error frame, so the other side sees a close.

| Refusal | Where | Detected by | kuilt throws |
|---|---|---|---|
| frame too large | any frame | length over the ceiling | `FrameTooLargeException` |
| truncated frame | any frame | EOF inside a body | `EOFException` |
| a malformed Hello | first frame | Hello checks 1 to 7 | a `HelloFormatException` subclass |
| self-connection | first frame | handshake step 3 | `HelloSelfConnectionException` |
| absent Hello | before the first frame | EOF, or nothing for 10 seconds | `HelloAbsentException`, also a `HelloFormatException` |

kuilt closes the connection on every handshake refusal, and `weave` throws. An
absent Hello is one that has not come after 10 seconds, too. An oversize length or a cut
body in place of the first frame is thrown as a `LinkNotOpenedException`, with the
exception named above as its cause.

After the handshake, kuilt closes it too: an oversize length or a cut body tears the
seam down with `CloseReason.Error`, carrying the exception named above, and
closes the connection. Frames still queued to send are dropped, so
nothing more is sent after the refusal. The application does not have to close
the seam first.

## 7. Versions

This is version 1, carried in the Hello's version byte.

- A version 1 peer sends `01` and MUST refuse every other version. That includes
  `00` and anything higher.
- There is **no negotiation** in version 1. A peer cannot offer several versions
  or fall back to an older one. Negotiation is future work, and a later version
  can add it, because the magic and version come before anything else.
- Optional additions that an older peer can safely ignore arrive as flag bits,
  not as a new version (section 2).
- Version 1 will never change: the golden vectors pin it. `paced` came later, as a flag bit, and
  a program written before it needs no change.

## 8. A paced link

Ann sends Bob a photo. Bob's phone is slow, and takes it a little at a time. Another
friend's phone has frozen, and takes nothing. TCP cannot tell Ann which is which: it says
when bytes reached a phone, not whether the program there read them. On a paced link each
side says how much it has taken. So a slow reader is waited for, and a stopped one is let
go after 10 seconds. A program can leave this out, and is then served as sections 1 to 7 say.

A link is paced when **both** Hellos carry bit `0001`. Then every body after the
Hello starts with a type byte, and the rest of this section holds.

| First byte | Frame | The rest of the body |
|---|---|---|
| `11` | `Open` | `window`, `u32`; `largestMessage`, `u32` |
| `12` | `Data` | the last piece of a message, or all of it |
| `14` | `More` | a piece of a message that goes on in the next piece |
| `13` | `Report` | `count`, eight bytes, big-endian, below 2^63 |

**`Open`.** Once a peer has accepted the other Hello, it sends one `Open`, which is always 9 bytes.
It says "I have let you in, and I am reading". It MUST NOT send anything else until it has read the
other side's `Open`. A peer that will not let the other in closes instead. kuilt allows 10 seconds
from the start of the connection to the other side's `Open`.

- `window` is how much the other side may have on its way at once. It is at least 65,536.
- `largestMessage` is the largest message this side takes, and the longest body. It is at least 9. A
  peer MUST NOT send a message above the other side's, nor a body that is longer with its type byte.

kuilt sends 262,144 and 16,777,216. An `Open` of another length, or with a smaller number than those
two limits, refuses the connection.

**Pieces.** A message of up to 65,472 bytes is one `Data`. A larger one is cut: a `More` for each piece
but the last, and a `Data` for the last. Pieces of two messages never mix. A piece carries at most 65,472
bytes, and a `More` at least one. A `Report` MAY come between two pieces. An empty message is a `Data`
with nothing after its type byte.

A small `largestMessage` makes the pieces smaller. With 1,000, a message of 1,000 bytes is a `More` with 999
of them and a `Data` with the last. So every program that reads a paced link has to join pieces.

**Reports.** Each side counts the pieces it has taken off the link, `Data` and `More` alike, from the first one
on. A `Report` carries that count. A piece counts once its receiver has passed it on, so a program that has
stopped reading stops counting. Send a `Report` within 100 ms of taking a piece, and at once when a
quarter of the window you gave has been taken and not yet reported. Better, send it at once whenever nothing more
waits for your program, so that no late timer holds it back. A `Report` that is due goes before the
next piece, but while a piece of yours waits, send it between two `Report`s. Nothing answers a `Report`, and an idle link sends none. One that names a lower count than the
last is ignored.

**The same count again** says that the program goes on, though it has not come to your next piece yet. A peer
MAY send its last `Report` again while a message waits for its program, if the program has taken something
since. It SHOULD leave a few seconds between two of them: kuilt leaves a third of its 10 seconds. A program that has
stopped sends none.

**The window.** Each piece counts for its payload and 64 bytes more, so a full one counts for 65,536.
What a sender has sent, and has not heard reported, MUST NOT count for more than the other side's
`window`. A sender with no room waits for a `Report`.

**Keep reading.** The window is a promise: a peer MUST keep that much room, and read its socket
even while its program takes nothing. Otherwise its partner's reports wait behind data that
nobody reads.

**Letting go.** While something it sent is unreported, a peer runs a clock. A `Report` with a higher
count, or with the same one again, starts the clock again. What arrives counts too, up to one window between two such reports:
65,536 buys the whole 10 seconds, and less buys its share. When the clock reaches 10 seconds, kuilt cuts the
connection and tears its seam with `CloseReason.Error`. The time and the clock are each peer's own policy. The
frames are not.

**What ends a paced link.** Any of these is an error, and the peer that sees it closes:

- a type byte not in the table, a body with none, or a second `Open`;
- a `Report` that is not 9 bytes, or that names more pieces than were sent;
- a piece over 65,472 bytes, or an empty `More`;
- more than the window, or a message over `largestMessage`;
- EOF after a `More` and before its `Data`. The stream was cut, although it ends between two
  frames. The pieces MUST NOT be delivered as a message.

How it works inside kuilt, and why each number is what it is, are in
[link-stall.md](architecture/link-stall.md).

## 9. The golden vectors

[`tcp-wire-v1.vectors.json`](../kuilt-stream/wire/tcp-wire-v1.vectors.json) is
plain JSON. Byte strings are lowercase hex, and `note` fields are commentary for
humans. An implementation can run every section as a table test.

| Section | Each entry gives | A conforming implementation |
|---|---|---|
| `helloLayout` | one Hello field, in order | composes each `hello` body from it |
| `hello` | `peerId`, `body`, `frame` | encodes `peerId` to exactly `body` and `frame`, and decodes `frame` back to `peerId` |
| `helloAccepts` | a Hello `body` kuilt never sends, and its `peerId` | decodes `body` to `peerId` |
| `frames` | `payload`, `frame` | frames `payload` as exactly `frame`, and reads `frame` back as `payload` |
| `helloRefusals` | a Hello `body` and its `refusal` | refuses `body` with that refusal |
| `streams` | raw `bytes`, the `frames` delivered, and the `end` | delivers exactly `frames`, then ends as `end` |
| `handshake` | sides `a` and `b`: `peerId`, payloads `sends`, and `bytes` written | given the other side's `bytes` as input, writes exactly its own `bytes` and receives the other's `sends` |
| `handshakeRefusals` | `selfId`, the `received` bytes, and the `refusal` | refuses the handshake with that refusal, and closes |

The `refusal` names in `helloRefusals` are the ones in section 2's table. The
handshake adds `self-connection` and `absent`. Stream `end` values are
`clean-close`, `truncated-frame` (any EOF that is not at a frame boundary), and
`frame-too-large`.

[`tcp-wire-v1-paced.vectors.json`](../kuilt-stream/wire/tcp-wire-v1-paced.vectors.json) holds
section 8. The first file knows nothing of it, and never changes.

| Section | Each entry gives | A conforming implementation |
|---|---|---|
| `openLayout` | one field of an `Open`, in order | composes kuilt's own `Open` from it and the numbers at the top |
| `exchanges` | the `steps` of a conversation between `a` and `b`: who sends each `frame`, and the `message` it completes | played as either side, writes exactly its own frames in this order, and receives the other's messages |
| `pieces` | a message of `size` bytes, each `fill`, and its `frames`: a `head`, then `payload` bytes of it. `largestMessage`, where given, is what the `Open` of the side that reads it says | cuts the message so, and puts it together again |
| `streams` | raw `bytes` that follow `farGreeting`, the `messages` delivered, and the `end` | delivers exactly `messages`, then ends as `end` |
| `openRefusals` | the `body` of a frame in the place of an `Open` | refuses the connection |

Its `end` values are `clean-close`, `truncated-message` (EOF between two pieces of one message), and
`refused` (any other error in section 8's list).

kuilt keeps an exact copy of each file in its test sources, and a JVM test fails
if the two ever differ. Edit the JSON, then paste it whole into
`TcpWireV1Vectors.kt` or `TcpWireV1PacedVectors.kt`.
