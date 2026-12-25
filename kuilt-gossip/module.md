# Module kuilt-gossip

Spreads shared data across a group by having each device pass on what it hears, so
news reaches a device that has no direct link to the one it came from. By default
a device passes each update to **every** device it is linked to. In a large group
where everyone is linked to everyone that is a lot of copies, so there you can
have each device keep in touch with only a **handful** of others instead: the work
each device does then grows with the size of its handful, not with the size of the
whole group.

A background safety net (the anti-entropy reconcile in `kuilt-quilter`) guarantees
everyone still ends up agreeing even if a link is briefly missing, so the network
of neighbours only has to be *usually* connected, not perfectly so.

Under the hood this is a `GossipSeam : Seam` that floods each broadcast to its
active neighbours and drops the duplicates. It exposes two views: the active
neighbours (deltas + GC) and the base seam's membership (anti-entropy sampling).
Who fills the active view is a pluggable `TopologyPolicy`. See
`docs/gossip-mesh-design.md`.

## Which devices to relay to

| `topology` | Relays to | Use it for |
|---|---|---|
| `FullFanout`, the default | every link | any mesh, and a hub that re-floods to all its spokes |
| `RandomKRegular(random)` | a random sample of about `ln N` links | a large room whose members are **all linked to each other** |
| `TwoTier(core, attachment)` | by position | servers fully meshed, each fronting its own clients |

The default is right on any mesh, because no device is left out. What it costs shows
on a full mesh, where every device relays to every other: one broadcast is
(N − 1)² frames. A sample costs at most N·k. Measured by
`GossipBroadcastScalingTest` in `kuilt-scale`, in relayed frames per broadcast:

| Devices, all linked | `FullFanout` | `RandomKRegular` |
|---|---|---|
| 5 | 16 | 16 |
| 10 | 81 | 44 |
| 20 | 361 | 95 |
| 40 | 1,521 | 237 |

Each device also runs one heartbeat detector per active neighbour, so that cost
follows the same choice.

A neighbour silent for 15 s, such as a phone that went to sleep, is no longer
broadcast to. It is still pinged every 5 s while it stays linked, and is broadcast
to again within 10 s of answering. `Quilter`'s anti-entropy repairs what it missed.

`RandomKRegular` draws a seeded random *k-out* sample of the roster, so the union of
everyone's choices is connected with high probability. It heals the sample on
membership change with per-peer jitter, and promotes a spare from a short standby
list when a neighbour fails. Seed its `random` per device, and never use it where
some devices are not linked to each other: the next section shows what goes wrong.

## A lobby where not every device links to every other

A hostless nearby lobby is one `Quilter` per device over one `GossipSeam` on a mesh
where each phone links only to the phones in range of it. Two settings decide how
well it works: which neighbours each phone relays to, where the default is right,
and how often anti-entropy runs, where it is not.

**Relay to every link: leave `topology` at its default.** `RandomKRegular` relays
to a random sample of about four neighbours, chosen from the phone's links. A phone
with five or more links leaves some of them out. Nothing makes the choice
symmetric, so a phone whose only link leaves it out gets no relayed frame at all.
It hears every write by anti-entropy alone, and the hub's oldest unacked write stays
buffered until then. The tests measured this on a hub with five links and a leaf
linked to the hub alone. When the five links existed from the start, the hub left
the leaf out in 6 of 20 seeds. When the leaf's link formed last, the hub left it
out in all 20, because the hub keeps the neighbours it already holds. A left-out
leaf waited 10 to 225 seconds for each write at five-second rounds. Under the default
every seed heard the write at once, whichever link formed last. A phone's links are bounded by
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

**So a lobby sets `antiEntropyInterval` to a few seconds.** A round sends one
device a digest of the state, not the state, and the state follows only when the
two disagree, so a round between devices that already agree stays small however
large the state grows. Keep it well above `GossipSeam`'s `reorderGrace` (below).

The default `deltaTargets` is right too: `peers` on a partial mesh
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
