# kuilt-primitives — session: frames

Routes for one member's frames, for which member hosts, and for a last frame before leaving.
The other session routes are in `rejoin.md`, `identity.md`, `personas.md`, `personas-rooms.md`, `personas-store.md`, `liveness.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|`room.incoming.filter { it.sender == peer }`, a member's first frame lost before subscribing|`Room.incomingFrom` (`FramesLost`)|`session.md#per-member-frames`|
|"the host is whoever spoke first", a host id in your own hello, a `broadcast` meant for the host alone|`Room.hostId`, with `RoomFrame.sender` or `Room.sendTo`|`session.md#per-member-frames`|
|a `delay` between a last send and `leave`/`close`|`Room`/`Seam.flush` → `FlushOutcome`|`session.md#a-last-frame-before-leaving`|
