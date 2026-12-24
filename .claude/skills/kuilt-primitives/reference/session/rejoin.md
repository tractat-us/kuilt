# kuilt-primitives — session: rejoin and reconnect

Routes for a room after a drop: rejoining, after an app kill too, why the drop happened, retry back-off, and an id every peer agrees on.
The other session routes are in `identity.md`, `personas.md`, `personas-rooms.md`, `personas-store.md`, `liveness.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a rejoin/reconnect loop, a resume token, a grace window, a `(room, device) → seat` record; rejoining after an app kill; who came back; why a rejoin was refused; a peer id kept across processes|nothing to call: the room says Hello again, its `DeviceKeyStore` proves the seat, and it ends `Resumed` (seat back) or `Readmitted` (a new membership, roster rebuilt) — `RoomConformanceSuite`'s return rows; after a kill, the launch's plain `join` over the same store; `Resumed`, `LeaveReason.Superseded(by)`; `HostLost.reason` (`FailureReason.Refused` → `code.retryable`); a new peer id per process — a reused superseded one ends `Superseded(by)`|`session.md#rejoin--reconnect`|
|leaving a room and joining it again over one `MuxClientLoom`; a loom per sitting so a rejoin is not torn|await `Room.leave()`, then a plain `join`: a closed channel's name opens afresh|`session.md#rejoin--reconnect`|
|a "why did we drop" classifier; a retry/back-off loop; a per-session id every peer agrees on|`MembershipEvent.Partitioned.reason` + `HostLost.reason` (`ReconnectReason`/`FailureReason`); `ExponentialBackoff`; `Room.roomId`/`RoomFactory.host(…, roomId = …)`|`session.md#rejoin--reconnect`|
