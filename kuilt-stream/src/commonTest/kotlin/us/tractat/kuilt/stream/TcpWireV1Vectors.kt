package us.tractat.kuilt.stream

// wire vectors: a TCP link
/**
 * A verbatim copy of `kuilt-stream/wire/tcp-wire-v1.vectors.json`, the TCP wire's golden vectors.
 *
 * Embedded because a commonTest cannot read a file on every target. `TcpWireVectorsFixtureTest`
 * (jvmTest) fails when this copy and the checked-in file differ, so edit the JSON, then paste it here
 * whole.
 */
internal const val TCP_WIRE_V1_VECTORS: String = """{
  "format": "kuilt-tcp-wire-vectors",
  "wireVersion": 1,
  "spec": "docs/tcp-wire.md",
  "maxFrameSize": 16777216,
  "helloLayout": [
    { "field": "magic", "bytes": 4, "value": "6b75696c" },
    { "field": "version", "bytes": 1, "value": "01" },
    { "field": "flags", "bytes": 2, "value": "0000" },
    { "field": "idLen", "bytes": 2, "encoding": "u16be" },
    { "field": "id", "bytes": "idLen", "encoding": "utf8" }
  ],
  "hello": [
    {
      "name": "hello-ascii",
      "note": "PeerId 'alice'. Body = magic 6b75696c, version 01, flags 0000, idLen 0005, id.",
      "peerId": "alice",
      "body": "6b75696c0100000005616c696365",
      "frame": "0000000e6b75696c0100000005616c696365"
    },
    {
      "name": "hello-utf8-multibyte",
      "note": "PeerId 'Zoë🧵' (Z, o, U+00EB, U+1F9F5): 4 code points, 8 UTF-8 bytes. idLen counts bytes.",
      "peerId": "Zoë🧵",
      "body": "6b75696c01000000085a6fc3abf09fa7b5",
      "frame": "000000116b75696c01000000085a6fc3abf09fa7b5"
    },
    {
      "name": "hello-uuid",
      "note": "A random-UUID PeerId, the shape kuilt mints by default: 36 ASCII bytes, idLen 0024.",
      "peerId": "3f2c8a1e-7b4d-4e9a-9c1f-0a2b3c4d5e6f",
      "body": "6b75696c010000002433663263386131652d376234642d346539612d396331662d306132623363346435653666",
      "frame": "0000002d6b75696c010000002433663263386131652d376234642d346539612d396331662d306132623363346435653666"
    }
  ],
  "helloAccepts": [
    {
      "name": "flags-high-bit-ignored",
      "note": "flags 8000. A v1 sender sends 0000; a receiver ignores bits it does not know.",
      "body": "6b75696c0180000005616c696365",
      "peerId": "alice"
    },
    {
      "name": "flags-all-bits-ignored",
      "note": "flags ffff, also ignored.",
      "body": "6b75696c01ffff0005616c696365",
      "peerId": "alice"
    }
  ],
  "frames": [
    {
      "name": "payload-binary",
      "note": "An opaque 5-byte payload. The frame is its length, then the bytes, and nothing else.",
      "payload": "00017f80ff",
      "frame": "0000000500017f80ff"
    },
    {
      "name": "payload-empty",
      "note": "A zero-length payload is a legal frame: a bare 00000000 prefix.",
      "payload": "",
      "frame": "00000000"
    }
  ],
  "helloRefusals": [
    {
      "name": "legacy-bare-utf8",
      "note": "The pre-v1 hello: the PeerId as bare UTF-8, with no magic.",
      "body": "616c696365",
      "refusal": "bad-magic"
    },
    {
      "name": "legacy-bare-utf8-starting-kuil",
      "note": "A pre-v1 hello whose id happens to start with 'kuil'. The magic matches; the next byte (0x74, 't') is not a supported version.",
      "body": "6b75696c742d70656572",
      "refusal": "unsupported-version"
    },
    {
      "name": "short-foreign-body",
      "note": "Two bytes that disagree with the magic. Magic is checked first, so this is foreign, not truncated.",
      "body": "6b00",
      "refusal": "bad-magic"
    },
    {
      "name": "empty-body",
      "note": "A zero-length first frame. Legal as a payload, refused as a hello.",
      "body": "",
      "refusal": "truncated"
    },
    {
      "name": "magic-prefix-only",
      "note": "Two bytes that agree with the magic as far as they go. Magic is compared over the bytes present, so this is truncated, not foreign.",
      "body": "6b75",
      "refusal": "truncated"
    },
    {
      "name": "magic-only",
      "note": "The magic and nothing after it: there is no version byte to read.",
      "body": "6b75696c",
      "refusal": "truncated"
    },
    {
      "name": "version-2",
      "body": "6b75696c0200000005616c696365",
      "refusal": "unsupported-version"
    },
    {
      "name": "version-0",
      "body": "6b75696c0000000005616c696365",
      "refusal": "unsupported-version"
    },
    {
      "name": "header-truncated",
      "note": "Magic, version and flags present; idLen cut to one byte.",
      "body": "6b75696c01000000",
      "refusal": "truncated"
    },
    {
      "name": "idlen-long-by-one",
      "note": "idLen says 6; only 5 id bytes follow.",
      "body": "6b75696c0100000006616c696365",
      "refusal": "id-length-mismatch"
    },
    {
      "name": "idlen-short-by-one",
      "note": "idLen says 4; 5 id bytes follow. v1 forbids trailing bytes.",
      "body": "6b75696c0100000004616c696365",
      "refusal": "id-length-mismatch"
    },
    {
      "name": "idlen-max",
      "note": "idLen ffff with 5 id bytes: refused from the header alone.",
      "body": "6b75696c010000ffff616c696365",
      "refusal": "id-length-mismatch"
    },
    {
      "name": "empty-id",
      "body": "6b75696c0100000000",
      "refusal": "empty-id"
    },
    {
      "name": "utf8-bad-continuation",
      "note": "c3 opens a 2-byte sequence; 28 is not a continuation byte.",
      "body": "6b75696c0100000002c328",
      "refusal": "invalid-utf8"
    },
    {
      "name": "utf8-overlong-2-byte",
      "note": "c0 80 is an overlong encoding of U+0000.",
      "body": "6b75696c0100000002c080",
      "refusal": "invalid-utf8"
    },
    {
      "name": "utf8-overlong-3-byte",
      "note": "e0 80 80 is an overlong encoding of U+0000.",
      "body": "6b75696c0100000003e08080",
      "refusal": "invalid-utf8"
    },
    {
      "name": "utf8-encoded-surrogate",
      "note": "ed a0 80 encodes the lone surrogate U+D800, which well-formed UTF-8 forbids.",
      "body": "6b75696c0100000003eda080",
      "refusal": "invalid-utf8"
    },
    {
      "name": "utf8-above-max-code-point",
      "note": "f4 90 80 80 would be U+110000, past the last code point.",
      "body": "6b75696c0100000004f4908080",
      "refusal": "invalid-utf8"
    },
    {
      "name": "utf8-lone-continuation",
      "note": "80 is a continuation byte with nothing to continue.",
      "body": "6b75696c010000000180",
      "refusal": "invalid-utf8"
    },
    {
      "name": "utf8-truncated-sequence",
      "note": "e2 82 opens a 3-byte sequence and stops one byte short.",
      "body": "6b75696c0100000002e282",
      "refusal": "invalid-utf8"
    }
  ],
  "streams": [
    {
      "name": "close-at-frame-boundary",
      "note": "Two frames, then EOF exactly after the second: a clean close.",
      "bytes": "0000000470696e6700000000",
      "frames": ["70696e67", ""],
      "end": "clean-close"
    },
    {
      "name": "eof-mid-body",
      "note": "The prefix promises 10 bytes; 2 arrive, then EOF.",
      "bytes": "0000000a0102",
      "frames": [],
      "end": "truncated-frame"
    },
    {
      "name": "eof-mid-body-after-a-good-frame",
      "note": "The first frame is delivered; the second is cut short.",
      "bytes": "00000001aa00000003bb",
      "frames": ["aa"],
      "end": "truncated-frame"
    },
    {
      "name": "eof-mid-prefix",
      "note": "EOF two bytes into a length prefix. A cut stream, not a clean close: only EOF at a frame boundary is graceful.",
      "bytes": "00000001aa0000",
      "frames": ["aa"],
      "end": "truncated-frame"
    },
    {
      "name": "prefix-exactly-max",
      "note": "01000000 is exactly 16 MiB, which the ceiling admits. The body never arrives, so the stream ends truncated rather than too large. This reds an exclusive ceiling.",
      "bytes": "01000000",
      "frames": [],
      "end": "truncated-frame"
    },
    {
      "name": "prefix-one-over-max",
      "note": "01000001 is 16 MiB + 1, over the default ceiling.",
      "bytes": "01000001",
      "frames": [],
      "end": "frame-too-large"
    },
    {
      "name": "prefix-high-bit-set",
      "note": "80000000 is negative as a signed 32-bit int and over the ceiling as an unsigned one. Refused either way.",
      "bytes": "80000000",
      "frames": [],
      "end": "frame-too-large"
    },
    {
      "name": "prefix-all-ones",
      "bytes": "ffffffff",
      "frames": [],
      "end": "frame-too-large"
    }
  ],
  "handshake": {
    "name": "two-sided-transcript",
    "note": "a dials b. Each writes its Hello first, without waiting, then its payloads, then closes at a frame boundary. 'bytes' is everything that side writes, in order. Each side's payload arrives right behind its Hello, and the receiver accepts it.",
    "a": {
      "peerId": "alice",
      "sends": ["70696e67"],
      "bytes": "0000000e6b75696c0100000005616c6963650000000470696e67"
    },
    "b": {
      "peerId": "bob",
      "sends": ["706f6e67"],
      "bytes": "0000000c6b75696c0100000003626f6200000004706f6e67"
    }
  },
  "handshakeRefusals": [
    {
      "name": "self-connection",
      "note": "The peer's Hello names our own id.",
      "selfId": "alice",
      "received": "0000000e6b75696c0100000005616c696365",
      "refusal": "self-connection"
    },
    {
      "name": "closed-before-hello",
      "note": "EOF before any frame arrives.",
      "selfId": "alice",
      "received": "",
      "refusal": "absent"
    },
    {
      "name": "first-frame-not-a-hello",
      "note": "The peer's first frame is a payload, not a Hello.",
      "selfId": "alice",
      "received": "0000000470696e67",
      "refusal": "bad-magic"
    }
  ]
}
"""
