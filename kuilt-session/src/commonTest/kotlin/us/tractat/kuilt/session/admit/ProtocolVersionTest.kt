package us.tractat.kuilt.session.admit

import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The admit-time version gate after the supersession bump (#3213).
 *
 * v3 added the device key and the joiner nonce to the Hello (#3210); v4 makes admission wait on the
 * joiner's signed proof of that key (#3211); v5 decides that proof against the seats the host holds,
 * and marks a restored seat on its Welcome (#3212); v6 lets a known key under a new peer id take over
 * its partitioned seat, and names the successor on the superseded member's Farewell. A v5 peer reads
 * that Farewell as a clean leave, and a superseded v5 joiner would reconnect. The spec rules out
 * mixed versions (Decided 10), so v5 is refused alongside every older peer.
 *
 * v7 (#3215) retires the `Resume` frame, and every answer names the Hello it answers, so a v6 joiner,
 * which reads neither, is refused too.
 *
 * v8 (#3221) issues a pass on the direct Welcome, renews it while the member is connected, and says
 * on every Reject whether its code is retryable. A v7 joiner keeps no pass and would retry an app's
 * terminal refusal, so it is refused.
 *
 * v9 (#3222) reads the pass: a joiner presents it in its Proof, and a host lets a device inside it
 * back in unvetted, marking the Welcome. A v8 joiner presents none, so it is refused.
 *
 * v10 (#3951) adds the election priority, a lobby frame sent before any admission. A v9 peer drops
 * that frame and counts every peer as priority 0, which is what a v10 lobby counts it as, so v9 stays
 * admitted (Decided 30 keeps the minimum at 9 for the personas epic).
 *
 * v11 (personas Task 5.2) challenges a v11 joiner with a version-2 challenge, which signs in the room
 * its Hello named, and reads a persona's statements beside its proof. A v9 or v10 joiner is still
 * admitted: it is challenged with version 1, the only one it reads, as its device.
 *
 * v12 (personas Task 5.3) signs the direct Welcome to a v12 joiner and shows the host's persona
 * statements beside it. A v11 joiner is still admitted, on the unsigned Welcome it reads.
 *
 * v13 (personas Task 5.5) signs version 2 of that Welcome, over the membership, return kind,
 * previous peer id and pass beside it, and issues persona passes. A v12 joiner is still admitted, on
 * the version-1 Welcome and the key passes it reads.
 *
 * v14 (personas Task 7.2, part one) changes nothing a room's joiner sends or reads: it marks the hub
 * link's wire change, a persona device's graph frame after the upgrade. A v13 joiner is still admitted.
 *
 * v15 (personas Task 7.2, part two) changes nothing a room's joiner sends or reads either: it marks a
 * hub's new close code, `Busy`. A v14 joiner is still admitted.
 *
 * v16 (#3954) changes nothing a room's joiner sends or reads either: it marks the hub link's control
 * frames, which carry a hub room's chosen id. A v15 joiner is still admitted.
 *
 * v17 (personas Task 10.1) drops version 1 of the challenge, the admission proof and the device
 * proof, which every build since v11 still read. It is the last link of the personas epic's chain
 * (Decided 30), and the minimum moves up with it: a v16 joiner would still answer a version-1
 * challenge, so it is refused, as every older one is.
 *
 * v18 (#4123) has the host sign every roster entry it tells a member of, and every member check it.
 * A v17 member would take a forged one, so it is refused.
 *
 * v19 (#4261) reads a delegation, the person's statements and a published list beside a persona's proof.
 * A v18 joiner shows none and a v18 host ignores them, so v18 stays admitted.
 *
 * v20 (#4425, #4426) has the host number and sign what it says of its members, and a member sign its own
 * `Goodbye`. A v19 peer would take an unsigned departure, and could not read a signed one, so it is refused.
 *
 * v21 (#4518) changes how bonded paths greet and number their frames. The two cannot read each other there.
 *
 * v22 (#4372) adds a field to the first frame on a link of `:kuilt-nw`. The two close each other's links there.
 *
 * v23 (#4572) changes how a mesh opens its links. A v22 peer that comes over any other link is still read, so v22
 * stays admitted.
 *
 * v24 (#4572) changes how a WebRTC link opens, and nothing else. So v22 and v23 stay admitted.
 *
 * A version-less peer predates #1569 and stays locked out, as it has been since v2 (#1994).
 */
class ProtocolVersionTest {

    @Test
    fun `the version line is 24 and admits 22 to 24`() {
        assertAll(
            { assertEquals(24, ProtocolVersion.CURRENT) },
            { assertEquals(22, ProtocolVersion.MIN_SUPPORTED) },
            { assertEquals(24, ProtocolVersion.MAX_SUPPORTED) },
        )
    }

    @Test
    fun `only versions 22 to 24 are admitted`() {
        assertAll(
            // Positive control: a gate that refused everything would satisfy the negatives.
            { assertTrue(ProtocolVersion.isSupported(24)) },
            { assertTrue(ProtocolVersion.isSupported(23), "only its WebRTC links differ") },
            { assertTrue(ProtocolVersion.isSupported(22), "a v22 peer reads everything but the links of a mesh or of WebRTC") },
            { assertFalse(ProtocolVersion.isSupported(null)) },
            { assertFalse(ProtocolVersion.isSupported(1)) },
            { assertFalse(ProtocolVersion.isSupported(2), "a v2 peer sends no device key") },
            { assertFalse(ProtocolVersion.isSupported(3), "a v3 peer sends no proof of its key") },
            { assertFalse(ProtocolVersion.isSupported(4), "a v4 peer reads no restored seat") },
            { assertFalse(ProtocolVersion.isSupported(5), "a v5 peer reads no supersession") },
            { assertFalse(ProtocolVersion.isSupported(6), "a v6 peer checks no answer against its Hello") },
            { assertFalse(ProtocolVersion.isSupported(7), "a v7 peer keeps no pass, and retries an app's terminal refusal") },
            { assertFalse(ProtocolVersion.isSupported(8), "a v8 peer presents no pass") },
            { assertFalse(ProtocolVersion.isSupported(9), "a v9 peer answers only a version-1 challenge") },
            { assertFalse(ProtocolVersion.isSupported(10), "and so does a v10 peer") },
            { assertFalse(ProtocolVersion.isSupported(11), "a v11 peer reads no signed Welcome") },
            { assertFalse(ProtocolVersion.isSupported(12), "a v12 peer reads only a version-1 signed Welcome") },
            { assertFalse(ProtocolVersion.isSupported(13), "a v13 peer still reads version 1, and answers it") },
            { assertFalse(ProtocolVersion.isSupported(14)) },
            { assertFalse(ProtocolVersion.isSupported(15)) },
            { assertFalse(ProtocolVersion.isSupported(16), "a v16 peer still answers a version-1 challenge") },
            { assertFalse(ProtocolVersion.isSupported(17), "a v17 peer checks no roster entry") },
            { assertFalse(ProtocolVersion.isSupported(18), "a v18 peer takes an unsigned departure") },
            { assertFalse(ProtocolVersion.isSupported(19), "and so does a v19 peer") },
            { assertFalse(ProtocolVersion.isSupported(20), "a v20 peer cannot read a v21 peer's bonded paths") },
            { assertFalse(ProtocolVersion.isSupported(21), "a v21 peer cannot read a v22 peer's hello over :kuilt-nw") },
            { assertFalse(ProtocolVersion.isSupported(25)) },
        )
    }
}
