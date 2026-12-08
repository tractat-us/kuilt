# kuilt-primitives — session: host election

Routes for electing a host, and re-electing one that left mid-lobby.
The other session routes are in `rejoin.md`, `identity.md`, `personas.md`, `personas-rooms.md`, `personas-store.md`, `liveness.md`, `frames.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a `host == selfId` check, re-electing a host that left mid-lobby|`SeamRoomFactory.electLobby` → `awaitRoom` → `ElectionOutcome.BecameHost` → `start()`|`session.md#host-election--the-lobby`|
|a low peer id to make one peer host|`electLobby(pattern, priority)`; highest wins, ties to lowest id|`session.md#host-election--the-lobby`|
