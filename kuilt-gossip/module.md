# Module kuilt-gossip

Spreads shared data across a group by having each device keep in touch with only
a **handful** of others, instead of everyone talking to everyone. In a small group
that makes no difference; in a large one it's the difference between practical and
not — the work each device does grows with the size of its handful, not with the
size of the whole group.

Each device picks a few neighbours to exchange updates with, and keeps a short
standby list so it can replace a neighbour that drops out. A background safety net
(the anti-entropy reconcile in `kuilt-quilter`) guarantees everyone still ends up
agreeing even if a neighbour link is briefly missing — so the network of
neighbours only has to be *usually* connected, not perfectly so.

Under the hood this is a roster-derived **k-regular partial view**: each peer
draws a seeded random *k-out* sample of the room roster (`k ≈ ln N`, so the union
of everyone's choices is connected with high probability), heals it on membership
change with per-peer jitter, and promotes a spare when a neighbour fails. Who
fills the view is a pluggable `TopologyPolicy`: the default `RandomKRegular`
partial mesh, or `FullFanout` when one hub should re-flood every broadcast to all
spokes (the hosted star). It wraps
the result as a `GossipSeam : Seam` exposing two views — the active neighbours
(deltas + GC) and the base seam's membership (anti-entropy sampling). See
`docs/gossip-mesh-design.md`.

## A lobby where not every device links to every other

A hostless nearby lobby is one `Quilter` per device over one `GossipSeam` on a mesh
where each phone links only to the phones in range of it. Two settings decide how
well it works: which neighbours each phone relays to, and how often anti-entropy
runs.

**Relay to every link: pass `topology = FullFanout`.** The default topology relays
to a random sample of about four neighbours, chosen from the phone's links. A phone
with five or more links leaves some of them out. Nothing makes the choice
symmetric, so a phone whose only link leaves it out gets no relayed frame at all.
It hears every write by anti-entropy alone, and the hub's oldest unacked write stays
buffered until then. The tests measured this on a hub with five links and a leaf
linked to the hub alone. When the five links existed from the start, the hub left
the leaf out in 6 of 20 seeds. When the leaf's link formed last, the hub left it
out in all 20, because the hub keeps the neighbours it already holds. A left-out
leaf waited 10 to 225 seconds for each write at five-second rounds. Under
`FullFanout` every seed heard the write at once. A phone's links are bounded by
radio range, so relaying to all of them stays cheap: a device relays each write once,
so each write crosses each link at most once each way, and dedup drops the copies.

**A write on a connected lobby then crosses every hop at once.** The relay carries
it device to device with no timer on the path, so the far end of a line of four, or
of two groups joined through one phone, has the write as soon as the frames arrive.

**A write made while there was no path crosses later, by anti-entropy.** When a
bridge phone arrives, or a split heals, the two devices on the new link swap whole
states at once. No device re-sends a state it merged, so every device further away
learns the write only from `QuilterConfig`'s `antiEntropyInterval` rounds, one
minute by default. Each hop takes a few rounds, about one per link the device that
is ahead has, because a round reconciles with one link drawn at random. In the
tested shapes the far end caught up after two or three rounds: two to three
minutes at the default, ten to fifteen seconds at five-second rounds.

**So a lobby also sets `antiEntropyInterval` to a few seconds.** A round sends one
device a digest of the state, not the state, and the state follows only when the
two disagree, so a round between devices that already agree stays small however
large the state grows. Keep it well above `GossipSeam`'s `reorderGrace` (below).

The default `deltaTargets` is right under `FullFanout`: `peers` on a partial mesh
lists direct links only, which are the devices a replica relays to and waits for
acks from.

Two things a lobby should expect rather than fix:

- **A device two hops away is not in `peers`, and a `sendTo` to it fails.**
  `Quilter`'s ack, resend and whole-state replies to such a device fail with
  `PeerNotConnected` and leave only a debug log. A delta that arrives behind a gap
  from a far writer is held, and lands at the next round, up to one interval later.
- **The first relayed frame from a writer a device has not heard before waits up to
  `reorderGrace`, two seconds by default,** in case earlier frames are still on the
  way. Writes after a new link forms can therefore take that long to show.

The tests are `QuilterPartialMeshTest` and `QuilterHubLeafTest` in `kuilt-quilter`,
on the partial-mesh harness `inMemoryGossipMeshOf` in `kuilt-gossip-test`.
