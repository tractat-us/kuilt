package us.tractat.kuilt.stream

// wire vectors: a paced TCP link
/**
 * A verbatim copy of `kuilt-stream/wire/tcp-wire-v1-paced.vectors.json`, the golden vectors of a paced TCP link.
 * It is kept in step the same way as [TCP_WIRE_V1_VECTORS].
 */
internal const val TCP_WIRE_V1_PACED_VECTORS: String = """{
  "format": "kuilt-tcp-wire-paced-vectors",
  "wireVersion": 1,
  "spec": "docs/tcp-wire.md",
  "flag": "0001",
  "window": 262144,
  "largestMessage": 16777216,
  "largestPiece": 65472,
  "openLayout": [
    { "field": "type", "bytes": 1, "value": "11" },
    { "field": "window", "bytes": 4, "encoding": "u32be" },
    { "field": "largestMessage", "bytes": 4, "encoding": "u32be" }
  ],
  "exchanges": [
    {
      "name": "both-ask",
      "note": "Both Hellos carry flag 0001, so each side sends an Open and a Report for what it took.",
      "a": "alice",
      "b": "bob",
      "steps": [
        { "from": "a", "is": "Hello", "frame": "0000000e6b75696c0100010005616c696365" },
        { "from": "b", "is": "Hello", "frame": "0000000c6b75696c0100010003626f62" },
        { "from": "a", "is": "Open", "frame": "00000009110004000001000000" },
        { "from": "b", "is": "Open", "frame": "00000009110004000001000000" },
        { "from": "a", "is": "Data", "message": "6869", "frame": "00000003126869" },
        { "from": "b", "is": "Report", "count": 1, "frame": "00000009130000000000000001" },
        { "from": "b", "is": "Data", "message": "796f", "frame": "0000000312796f" },
        { "from": "a", "is": "Report", "count": 1, "frame": "00000009130000000000000001" },
        { "from": "a", "is": "Data", "message": "", "frame": "0000000112" },
        { "from": "b", "is": "Report", "count": 2, "frame": "00000009130000000000000002" }
      ]
    },
    {
      "name": "one-asks",
      "note": "Bob's flags are 0000, so nothing is on: no Open, no Report, and each body is one message.",
      "a": "alice",
      "b": "bob",
      "steps": [
        { "from": "a", "is": "Hello", "frame": "0000000e6b75696c0100010005616c696365" },
        { "from": "b", "is": "Hello", "frame": "0000000c6b75696c0100000003626f62" },
        { "from": "a", "is": "message", "message": "6869", "frame": "000000026869" },
        { "from": "b", "is": "message", "message": "796f", "frame": "00000002796f" }
      ]
    }
  ],
  "pieces": [
    {
      "name": "one-byte-over",
      "note": "A message of 65,473 bytes, each ab. A More with the first 65,472 of them, then a Data with the last.",
      "fill": "ab",
      "size": 65473,
      "frames": [
        { "head": "0000ffc114", "payload": 65472 },
        { "head": "0000000212", "payload": 1 }
      ]
    },
    {
      "name": "exactly-one-piece",
      "note": "65,472 bytes still fit in one Data.",
      "fill": "cd",
      "size": 65472,
      "frames": [
        { "head": "0000ffc112", "payload": 65472 }
      ]
    },
    {
      "name": "the-far-end-takes-little",
      "note": "The other side's Open says 1,000. No body is longer than that, type byte included, so 1,000 bytes are cut.",
      "largestMessage": 1000,
      "fill": "ef",
      "size": 1000,
      "frames": [
        { "head": "000003e814", "payload": 999 },
        { "head": "0000000212", "payload": 1 }
      ]
    }
  ],
  "farGreeting": "0000000c6b75696c0100010003626f6200000009110004000001000000",
  "streams": [
    {
      "name": "close-after-a-message",
      "note": "Data 'hi', then EOF.",
      "bytes": "00000003126869",
      "messages": ["6869"],
      "end": "clean-close"
    },
    {
      "name": "two-pieces-are-one-message",
      "note": "More 'hi', then Data '!'.",
      "bytes": "00000003146869000000021221",
      "messages": ["686921"],
      "end": "clean-close"
    },
    {
      "name": "a-report-of-nothing-new",
      "note": "Report 0 says nothing new, and does no harm.",
      "bytes": "00000009130000000000000000",
      "messages": [],
      "end": "clean-close"
    },
    {
      "name": "eof-between-two-pieces",
      "note": "Data 'hi', then More 'yo', then EOF at a frame boundary. The second message never ended, so the stream was cut.",
      "bytes": "000000031268690000000314796f",
      "messages": ["6869"],
      "end": "truncated-message"
    },
    {
      "name": "a-type-nobody-knows",
      "bytes": "0000000115",
      "messages": [],
      "end": "refused"
    },
    {
      "name": "an-empty-frame",
      "note": "An empty message is the frame 0000000112. A frame with no type byte is an error.",
      "bytes": "00000000",
      "messages": [],
      "end": "refused"
    },
    {
      "name": "a-second-open",
      "bytes": "00000009110004000001000000",
      "messages": [],
      "end": "refused"
    },
    {
      "name": "a-more-with-nothing-in-it",
      "bytes": "0000000114",
      "messages": [],
      "end": "refused"
    },
    {
      "name": "a-short-report",
      "bytes": "000000081300000000000000",
      "messages": [],
      "end": "refused"
    },
    {
      "name": "a-report-of-more-than-was-sent",
      "note": "The reader has sent nothing, and hears that one piece of it was taken.",
      "bytes": "00000009130000000000000001",
      "messages": [],
      "end": "refused"
    }
  ],
  "openRefusals": [
    { "name": "window-too-small", "note": "65,535. A full piece counts for 65,536 and would never fit.", "body": "110000ffff01000000" },
    { "name": "largest-message-too-small", "note": "8. A Report is 9 bytes.", "body": "110004000000000008" },
    { "name": "too-short", "body": "1100040000" },
    { "name": "too-long", "body": "11000400000100000000" },
    { "name": "not-an-open", "note": "A Data where the Open should be.", "body": "126869" },
    { "name": "empty", "body": "" }
  ]
}
"""
