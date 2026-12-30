package us.tractat.kuilt.session.admit

import us.tractat.kuilt.identity.VersionRange
import us.tractat.kuilt.test.assertAll
import kotlin.test.Test
import kotlin.test.assertEquals

/**
 * The versions this build speaks, and what each step of the line changed.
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
 * v25 (#4572) has the joiner state a range of versions, and the host sign both ranges in version 3 of the
 * challenge. A v24 joiner states one number and cannot read that challenge, so it is refused.
 *
 * v26 (#4572) offers to pace a TCP link between two peers. An end that does not offer it still gets a link, so v25
 * stays admitted.
 *
 * v27 (#4565) changes how a WebSocket link between two peers opens, and nothing else. A v26 peer that comes over any
 * other link is still read, so v25 and v26 stay admitted.
 *
 * v28 (#4572) changes how `Quilter` writes shared data. An older member could join and never share any, so it is refused.
 *
 * v29 (#4750) changes how a list records what it threw away. An older member could join and lose every compacted list, so it is refused.
 *
 * v30 (#2747) changes how the servers of a cluster hand on a message. An older client could join and never get the log, so it is refused.
 *
 * v31 (#2747) changes how a `ByteArray` in shared data or in a game's action is written. An older member could join and read neither, so it is refused.
 *
 * v32 (#4853) changes how a room's heartbeats cross a gossip overlay. An older member could join and lose everybody in a quiet room, so it is refused.
 *
 * v33 (#4572) changes what the two ends of a mesh link say to choose between two links. The two cannot read each other there, and the floor
 * moves up with it.
 *
 * v34 (#4899) adds a field to a Raft voter's answer. A v33 member neither sends nor needs it, so it stays admitted.
 *
 * v35 (#4572) changes how a link of the Apple mesh opens. The two do not meet there, and over every other link they let each other in, so the
 * floor stays.
 *
 * v36 (#4572) does the same for a link over Nearby, so the floor stays again.
 *
 * v37 (#4572) gives every Raft message a new tag. An older member could join and read none of them, so it is refused.
 *
 * v38 (#4572) adds a field to what a Raft leader sends. An older member would show its app a leader that serves nobody, and no release speaks v37,
 * so it is refused.
 *
 * A version-less peer predates #1569 and stays locked out, as it has been since v2 (#1994).
 */
class ProtocolVersionTest {

    @Test
    fun `the version line is 38 and admits nothing older`() {
        assertAll(
            { assertEquals(38, ProtocolVersion.CURRENT) },
            { assertEquals(38, ProtocolVersion.MIN_SUPPORTED) },
            { assertEquals(VersionRange(38, 38), ProtocolVersion.SUPPORTED) },
        )
    }
}
