# kuilt-primitives — session: liveness and presence

Routes for who is still here, and who is nearby: heartbeats, reapers, a reconnecting flag, and your outage versus a peer's.
The other session routes are in `rejoin.md`, `identity.md`, `personas.md`, `personas-rooms.md`, `personas-store.md`, `frames.md`, `lobby.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a heartbeat, an idle reaper, "is this peer alive"; reaping an unjoined room; a `pendingSeats` map|`HeartbeatPartitionDetector`; `SoloDeadlineDetector`; `JoinerReconnectController`|`session.md#liveness--presence`|
|a "reconnecting…" flag, a `lastSeen` map, a seat-release countdown; that surface for a **game**; "you are offline" vs "theirs"|`Room.roster` + `Member.liveness` + `Liveness.Partitioned` (not `Room.events`); `RoomGameSession.presence`/`.roster` via `gameOverRoom`; `Room.localFabric` + `MembershipEvent.LocalFabricLost`/`LocalFabricRestored`|`session.md#liveness--presence`|
|"who is nearby" or "online now" in a hostless lobby, a last-seen TTL restarted by relayed heartbeats, ghosts of people who left|`LeasedPresence.open` (`:kuilt-presence`) → `publish`, `live`, `leave`; a hint, never admission|`session.md#who-is-nearby-before-any-room`|
