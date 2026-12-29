# Census ledger

A dated log of how large this repo's instruction files have grown and how many weak checks remain. One line is added whenever a big piece of work finishes, so slow growth shows up as a trend instead of a surprise.

## Living docs

- [`composite-order.md`](composite-order.md): how messages sent down two paths at once stay in order, and when to stop waiting for one.
- [`host-statements.md`](host-statements.md): what a host tells its members about each other, and when a member may believe it.
- [`personas.md`](personas.md): who can link a player across rooms, and what anonymous play rests on.
- [`presence.md`](presence.md): who is nearby right now, and how soon someone who left stops being listed.
- [`session.md`](session.md): who reads a connection while a lobby hands it to a room, so no message is lost.
- [`floor-changes.md`](floor-changes.md): three real changes tried against the rules for old and new phones in one room, and what the rules left open.
- [`link-stall.md`](link-stall.md): how a link tells a slow reader from one that has stopped. Accepted, partly built.
- [`link-layer.md`](link-layer.md): what a fabric says its link can do, and the one layer that supplies the rest. Accepted, partly built.
- [`nw-send.md`](nw-send.md): how a seam over `:kuilt-nw` sends, and what happens when one peer stops reading.
- [`nw-rejoin.md`](nw-rejoin.md): how a phone gets back in when it still believes in a dead connection.
- [`list-compaction.md`](list-compaction.md): what a deleted element of a shared list leaves behind, so that the others never move. Accepted and built for 0.8.
- [`quilter-send.md`](quilter-send.md): how much a replica leaves waiting behind such a peer, and how it joins the writes beyond that.
- [`json-document.md`](json-document.md): why a removed key that comes back can lose a write, and the document that ends it. Accepted, built.

## Census

- 2026-11-27 · epic #3159 closed · layer0 58/110 · tier-3 guards 0 · invariants without enforcer not measured · new ADR citations 0
- 2026-12-06 · epic #3916 phase 1 closed (10.1 waits) · layer0 58/110 · tier-3 guards 0 · invariants without enforcer not measured · new ADR citations 0 · root guide 402 lines (cap 190; 973 at the last census)

## Index

- [`locks.md`](locks.md): the locks of the replicator, the heddle node and control plane, and the warp node, and how a change is published after they are let go.
