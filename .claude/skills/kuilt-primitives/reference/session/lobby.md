# kuilt-primitives — session: host election and room hosts

Routes for electing a host, re-electing one that left mid-lobby, a table's room on a channel of the lobby's seam, and testing a room host of your own.
The other session routes are in `rejoin.md`, `identity.md`, `personas.md`, `personas-rooms.md`, `personas-store.md`, `liveness.md`, `frames.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a `host == selfId` check, re-electing a host that left mid-lobby|`SeamRoomFactory.electLobby` → `awaitRoom` → `ElectionOutcome.BecameHost` → `start()`|`session.md#host-election--the-lobby`|
|a low peer id to make one peer host|`electLobby(pattern, priority)`; highest wins, ties to lowest id|`session.md#host-election--the-lobby`|
|a second weave for a table's room beside the lobby, a seam per table|`NamedMux.loom(nameOf)` under a `SeamRoomFactory`, each table on its own channel|`session.md#a-room-on-a-channel-of-a-woven-seam`|
|a test for your `RoomHost`|`PerConnectionRoomHostConformanceSuite`/`SingleRoomHostConformanceSuite`|`session.md#testing-a-room-host`|
