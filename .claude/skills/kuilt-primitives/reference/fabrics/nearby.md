# kuilt-primitives — fabrics: nearby devices

Routes for finding the devices around you and meeting them in one room: discovery, departures, a desktop or Android in an iPhone's room, a lobby opened alone.
The other fabrics routes are in `servers.md` and `seams.md` beside this file.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|merging discovery feeds into one roster; a `try`/`catch` per browse feed|`discoveryRoster` (`onSourceFailure`)|`fabrics.md#discovery`|
|a sweeper over a discovery list — departed peers on screen|`PeerDiscoverySource.departures()` + `DiscoverySourceConformanceSuite`|`fabrics.md#peers-pile-up-and-are-never-removed`|
|a weave only to see who is nearby|`appleNwDiscoverySource`; JVM `desktopNwDiscoverySource`; Android `androidNwDiscoverySource`|`fabrics.md#who-is-nearby-before-anyone-joins`|
|a relay so a desktop or Android can join an iPhone's room|Mac JVM: `appleNwLoom` (`:kuilt-nw`); `:kuilt-nw-sockets`: PC `desktopNwLoom`, Android `androidNwLoom`|`fabrics.md#a-mac-and-an-iphone-in-one-room`|
|re-weaving so the first device in a lobby stays listed while alone; an infinite `weaveTimeout` for it|`weaveReturns = NwWeaveReturn.AtOnce` on any of the three looms|`fabrics.md#a-lobby-the-first-device-opens-alone`|
