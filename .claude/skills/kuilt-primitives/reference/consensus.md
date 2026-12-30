# kuilt-primitives — consensus

Routes for agreement: propose/commit turns, a server holding the log, consensus state that survives a restart, a group of one, one more voter.
Each `Jump to` names a section of `docs/agent-cookbook/<file>`; fetch it by the ladder in this skill's `SKILL.md`.
Rows pair `;`-separated groups in order.

|You're about to write…|Use instead|Jump to|
|---|---|---|
|a propose→commit turn/session facade, host election with a term|`GameSession` + `TurnSequencer`|`consensus.md#consensus--turns`|
|replaying the committed moves into an empty game after a restart|`TurnSequencer.eventsFrom(fromIndex)`|`consensus.md#rebuilding-a-game-from-the-log`|
|a server holding the log clients propose into, a client outliving its server|`ClusterClient` (`clusterClient`/`clusterClientWithNode`) + `ServerCluster` (`serverCluster`)|`consensus.md#when-one-of-the-peers-is-a-server`|
|a Raft term/vote/log surviving a restart, an `expect`/`actual` `RaftStorage`|`DurableStoreRaftStorage.open(store)` + `RaftStorageConformanceSuite`|`consensus.md#durable-consensus-state`|
|a one-voter Raft node, a `RaftTransport` with no peers, a node id that must survive a restart|`NoPeerRaftTransport(selfId)`|`consensus.md#a-raft-group-of-one`|
|one more voter for a running Raft group, `VoterNotCaughtUpException`, waiting until a learner has caught up|`RaftNode.changeMembershipWithRetry`: as a learner first, then as a voter|`consensus.md#adding-a-voter-to-a-running-raft-group`|
|`committed` that goes quiet after others updated, `LogNeedsUpdateException`, asking the user for an update|`RaftNode.needsUpdate`, `groupWaitsForUpdate`|`consensus.md#a-log-from-a-newer-kuilt`|
