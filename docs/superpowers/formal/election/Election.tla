------------------------------ MODULE Election ------------------------------
(***************************************************************************)
(* The election handshake, from `Freeze` to the first admission (#4335).   *)
(*                                                                         *)
(* Three phones are in one lobby. Peer 1 has the lowest id, so everyone    *)
(* elects it. It freezes the lobby, waits for both members to acknowledge, *)
(* sends `Commit`, and opens a room. A member that reads `Commit` opens    *)
(* its own room and says `Hello`, once. The host's room answers with       *)
(* `Challenge`, and the member is in.                                      *)
(*                                                                         *)
(* What can go wrong is the moment a peer's lobby stops reading its seam   *)
(* and its room starts. Each peer runs one of these builds:                *)
(*                                                                         *)
(*   "commitFirst"  `main` before #4333: send Commit, then swap the        *)
(*                  lobby's reader for the room's.                         *)
(*   "openFirst"    #4333: read the device key, run the round, swap the    *)
(*                  readers, open the room, then send Commit. A room that  *)
(*                  can't open gives the seam back.                        *)
(*   "openFirstLateKey"  #4333 as it first was: the key is read after the  *)
(*                  lobby's reader has stopped.                            *)
(*   "oneReader"    #4334: openFirst's order, and one reader that is never *)
(*                  stopped. It holds an admission frame until the room    *)
(*                  opens.                                                 *)
(*   "oneReaderCommitFirst"  that reader under the old order.              *)
(*   "oneReaderNoHold"       broken on purpose: one reader that drops an   *)
(*                  admission frame when the room is not open yet.         *)
(*                                                                         *)
(* Abstractions. Each lets the model do more than the code can, unless it  *)
(* is listed as a narrowing:                                               *)
(*  - there is no clock: a timeout may fire at any moment it is armed, a   *)
(*    key read may take any time, and a frame may be delayed for ever;     *)
(*  - a peer learns that another has gone at any time after it goes, and   *)
(*    frames the other sent before it went may still arrive;               *)
(*  - a decided host ignores a roster change it has not noticed yet.       *)
(* Narrowings, also listed in README.md:                                   *)
(*  - a frame is never lost by the network, only by a reader;              *)
(*  - `Proof` and `Welcome` are folded into the member's reading of        *)
(*    `Challenge`: both rooms are reading by then, so no reader changes;   *)
(*  - a member whose Commit is on its way reads it before its heartbeat    *)
(*    gives up (see Heartbeats);                                           *)
(*  - every priority is 0, nobody joins late, and nobody hosts alone.      *)
(***************************************************************************)
EXTENDS Naturals, Sequences, FiniteSets, TLC

CONSTANTS
    HostBuild,      \* the build peer 1 runs
    MemberBuild,    \* the build peers 2 and 3 run
    Losses,         \* how a lobby's reader can lose a frame: a subset of {"dropped", "cancelled"}
    AckGate,        \* TRUE: a member acknowledges only the host it elects. FALSE is broken on purpose
    HelloToAll,     \* TRUE: a joiner broadcasts its Hello, as the code does. FALSE: only to its host
    Faults,         \* which faults can happen: a subset of AllFaults
    MaxFaults,      \* how many of them one run can have
    MaxHeals        \* how many phones that went offline can come back

Peers == 1..3
Nobody == 0
Builds == {"commitFirst", "openFirst", "openFirstLateKey", "oneReader", "oneReaderCommitFirst",
           "oneReaderNoHold"}
ASSUME HostBuild \in Builds /\ MemberBuild \in Builds
ASSUME Losses \subseteq {"dropped", "cancelled"}
AllFaults == {
    "freezeTimeout",  \* the host gives up on a round and starts another
    "commitTimeout",  \* a member gives up on a Commit and acknowledges the same Freeze again
    "cancel",         \* the host's start() is cancelled
    "openFail",       \* the device key can't be read, or the room can't open
    "leave",          \* a peer closes its lobby or its room
    "cut",            \* one link goes
    "offline"}        \* one phone loses its network
ASSUME Faults \subseteq AllFaults

Build(p) == IF p = 1 THEN HostBuild ELSE MemberBuild
OneReader(p) == Build(p) \in {"oneReader", "oneReaderCommitFirst", "oneReaderNoHold"}
\* These builds read the device key before the round. The others read it as the room opens.
KeyFirst(p) == Build(p) \in {"openFirst", "oneReader", "oneReaderNoHold"}
CommitsFirst(p) == Build(p) \in {"commitFirst", "oneReaderCommitFirst"}

Frame(k, e) == [k |-> k, e |-> e]
NoFrame == Frame("none", 0)
RoundKinds == {"Freeze", "Commit", "Reopen"}
EmptyHand == [from |-> Nobody, f |-> NoFrame]
NoAck == <<Nobody, 0>>

VARIABLES
    phase,      \* what each peer is doing (see Phases)
    view,       \* view[p]: `Seam.peers` as p sees it, itself included
    closed,     \* the peers whose seam is closed
    links,      \* the links that are up, as two-element sets
    wasCut,     \* the links that were ever cut
    net,        \* net[s][r]: frames from s that r has not read, oldest first
    reader,     \* who reads p's seam: "lobby", "none", "room", or "one"
    hand,       \* the frame p's reader has taken and not acted on
    held,       \* held[p][s]: the admission frame the one reader keeps for p's room
    round,      \* round[p][s]: the newest Freeze, Commit or Reopen p's lobby heard from s
    epoch,      \* the host's round number
    roster,     \* the peers the current Freeze named
    acks,       \* who has acknowledged the current round
    toInvite,   \* who has not been sent Commit yet
    open,       \* whether p's room is open
    acked,      \* the host and round a member last acknowledged
    joined,     \* the host whose Commit a member read
    seated,     \* seated[p]: the members p's room has admitted
    broke,      \* an old host whose start() ended after it had sent a Commit, with no room
    gaveUpLive, \* a member's heartbeat gave up on a host that was about to send it Commit
    nFault, nHeal

vars == << phase, view, closed, links, wasCut, net, reader, hand, held, round, epoch, roster,
           acks, toInvite, open, acked, joined, seated, broke, gaveUpLive,
           nFault, nHeal >>
budgets == << nFault, nHeal >>
world == << view, closed, links, wasCut >>

Phases == {
    "idle",      \* a lobby, with no call waiting in it
    "readingKey", \* host: reading the device key, before the round
    "freezing",  \* host: in the freeze round
    "opening",   \* host: handing the seam over, and reading the device key if it has not yet
    "inviting",  \* host: sending Commit, one member at a time
    "hosting",   \* host: start() has returned a room
    "stuck",     \* an old host whose room failed to open: no room, no reader, leave() does nothing
    "waiting",   \* member: in awaitRoom()
    "joining",   \* member: has read Commit, handing its seam over
    "helloed",   \* member: has said Hello, room not reading yet
    "inRoom",    \* member: its room is reading
    "torn",      \* the election collapsed, and the call returned that
    "gone"}      \* left, with its seam closed

Link(p, q) == {p, q}
Up(p, q) == Link(p, q) \in links /\ p \notin closed /\ q \notin closed
Reach(p) == {q \in view[p] \ {p} : Up(p, q)}
Elected(p) == CHOOSE q \in view[p] : \A r \in view[p] : q <= r

\* Send `frames` from p to each of `targets` it can reach, in order.
Send(p, targets, frames) ==
    net' = [net EXCEPT ![p] = [q \in Peers |->
        IF q \in targets \cap Reach(p) THEN net[p][q] \o frames ELSE net[p][q]]]

\* One more of the run's faults.
Fault(kind) ==
    /\ kind \in Faults
    /\ nFault < MaxFaults
    /\ nFault' = nFault + 1
    /\ UNCHANGED nHeal

Init ==
    /\ phase = [p \in Peers |-> IF p = 1 THEN "idle" ELSE "waiting"]
    /\ view = [p \in Peers |-> Peers]
    /\ closed = {}
    /\ links = {Link(p, q) : p, q \in Peers} \ {{p} : p \in Peers}
    /\ wasCut = {}
    /\ net = [s \in Peers |-> [r \in Peers |-> << >>]]
    /\ reader = [p \in Peers |-> IF OneReader(p) THEN "one" ELSE "lobby"]
    /\ hand = [p \in Peers |-> EmptyHand]
    /\ held = [p \in Peers |-> [s \in Peers |-> NoFrame]]
    /\ round = [p \in Peers |-> [s \in Peers |-> NoFrame]]
    /\ epoch = [p \in Peers |-> 0]
    /\ roster = [p \in Peers |-> {}]
    /\ acks = [p \in Peers |-> {}]
    /\ toInvite = [p \in Peers |-> {}]
    /\ open = [p \in Peers |-> FALSE]
    /\ acked = [p \in Peers |-> NoAck]
    /\ joined = [p \in Peers |-> Nobody]
    /\ seated = [p \in Peers |-> {}]
    /\ broke = [p \in Peers |-> FALSE]
    /\ gaveUpLive = FALSE
    /\ nFault = 0 /\ nHeal = 0

-----------------------------------------------------------------------------
(* Reading. A lobby's reader takes a frame in one step and acts on it in   *)
(* another, so it can be cancelled in between. The room's reader and the   *)
(* one reader are never cancelled here, so they do both in one step.       *)

Take(p, s) ==
    /\ reader[p] = "lobby"
    /\ p \notin closed
    /\ hand[p] = EmptyHand
    /\ net[s][p] # << >>
    /\ hand' = [hand EXCEPT ![p] = [from |-> s, f |-> Head(net[s][p])]]
    /\ net' = [net EXCEPT ![s][p] = Tail(@)]
    /\ UNCHANGED << phase, world, reader, held, round, epoch, roster, acks, toInvite, open,
                    acked, joined, seated, broke, gaveUpLive, budgets >>

RoomReads(p) == reader[p] = "room" \/ (reader[p] = "one" /\ open[p])
IsHostRoom(p) == open[p] /\ p \notin closed /\ phase[p] \in {"inviting", "hosting"}

\* A challenge from s admits joiner p, if s's room is still there to take the answer.
Admits(s, p) == IsHostRoom(s) /\ Up(s, p)

\* The lobby drops a Hello or a Challenge: it is no lobby frame. With "dropped" left out of Losses,
\* a host that has finished its round sits on the frame instead.
MayDrop(p) == "dropped" \in Losses \/ phase[p] \notin {"inviting", "opening"}

\* p's lobby or room hears frame f from s, which has left the queues as `left`.
Hear(p, s, f, left) ==
    /\ UNCHANGED << phase, world, reader, epoch, roster, toInvite, open, acked, joined, broke,
                    gaveUpLive, budgets >>
    /\ IF RoomReads(p) THEN
            /\ UNCHANGED << held, round, acks >>
            /\ IF f.k = "Hello" /\ IsHostRoom(p) /\ s \in Reach(p)
               THEN /\ net' = [left EXCEPT ![p][s] = Append(@, Frame("Challenge", 0))]
                    /\ UNCHANGED seated
               ELSE /\ net' = left
                    /\ seated' = IF f.k = "Challenge" /\ phase[p] = "inRoom" /\ Admits(s, p)
                                 THEN [seated EXCEPT ![s] = @ \cup {p}] ELSE seated
       ELSE
            /\ net' = left
            /\ UNCHANGED seated
            /\ IF f.k \in RoundKinds
               THEN round' = [round EXCEPT ![p][s] = f] /\ UNCHANGED << held, acks >>
               ELSE IF f.k = "FreezeAck"
               THEN /\ acks' = IF phase[p] = "freezing" /\ f.e = epoch[p]
                               THEN [acks EXCEPT ![p] = @ \cup {s}] ELSE acks
                    /\ UNCHANGED << held, round >>
               ELSE IF reader[p] = "one" /\ Build(p) # "oneReaderNoHold"
               THEN \* kept for a sender not in `peers` too: it may not have shown up there yet
                    /\ held' = [held EXCEPT ![p][s] = f]
                    /\ UNCHANGED << round, acks >>
               ELSE MayDrop(p) /\ UNCHANGED << held, round, acks >>

Act(p) ==
    /\ hand[p] # EmptyHand
    /\ hand' = [hand EXCEPT ![p] = EmptyHand]
    /\ Hear(p, hand[p].from, hand[p].f, net)

Read(p, s) ==
    /\ reader[p] \in {"room", "one"}
    /\ p \notin closed
    /\ net[s][p] # << >>
    /\ Hear(p, s, Head(net[s][p]), [net EXCEPT ![s][p] = Tail(@)])
    /\ UNCHANGED hand

\* `collectorJob.cancelAndJoin()`. A frame in hand is lost, unless "cancelled" is left out of
\* Losses, when it goes back to the front of the seam.
StopLobbyReader(p) ==
    /\ phase[p] \in {"opening", "joining"}
    /\ reader[p] = "lobby"
    /\ reader' = [reader EXCEPT ![p] = "none"]
    /\ hand' = [hand EXCEPT ![p] = EmptyHand]
    /\ net' = IF "cancelled" \in Losses \/ hand[p] = EmptyHand THEN net
              ELSE [net EXCEPT ![hand[p].from][p] = << hand[p].f >> \o @]
    /\ UNCHANGED << phase, world, held, round, epoch, roster, acks, toInvite, open, acked,
                    joined, seated, broke, gaveUpLive, budgets >>

-----------------------------------------------------------------------------
(* The host: `start()`.                                                    *)

NewRound(p, before) ==
    /\ epoch' = [epoch EXCEPT ![p] = @ + 1]
    /\ roster' = [roster EXCEPT ![p] = view[p]]
    /\ acks' = [acks EXCEPT ![p] = {}]
    /\ phase' = [phase EXCEPT ![p] = "freezing"]
    /\ Send(p, view[p], before \o << Frame("Freeze", epoch[p] + 1) >>)

\* Peer 1's user taps Start, or a member whose host has gone is told it BecameHost and starts.
Start(p) ==
    /\ phase[p] \in {"idle", "waiting"}
    /\ Elected(p) = p
    /\ view[p] # {p}
    /\ IF KeyFirst(p)
       THEN /\ phase' = [phase EXCEPT ![p] = "readingKey"]
            /\ UNCHANGED << net, epoch, roster, acks >>
       ELSE NewRound(p, << >>)
    /\ UNCHANGED << world, reader, hand, held, round, toInvite, open, acked, joined, seated,
                    broke, gaveUpLive, budgets >>

\* The key has been read, however long that took. The round is with whoever is still there.
KeyRead(p) ==
    /\ phase[p] = "readingKey"
    /\ IF view[p] # {p} /\ Elected(p) = p
       THEN NewRound(p, << >>)
       ELSE /\ phase' = [phase EXCEPT ![p] = IF view[p] = {p} THEN "torn" ELSE "waiting"]
            /\ UNCHANGED << net, epoch, roster, acks >>
    /\ UNCHANGED << world, reader, hand, held, round, toInvite, open, acked, joined, seated,
                    broke, gaveUpLive, budgets >>

\* The round aborts: Reopen, then another round, or an end if p is alone or no longer elected.
AbortRound(p) ==
    IF view[p] # {p} /\ Elected(p) = p
    THEN NewRound(p, << Frame("Reopen", epoch[p]) >>)
    ELSE /\ phase' = [phase EXCEPT ![p] = IF view[p] = {p} THEN "torn" ELSE "waiting"]
         /\ Send(p, view[p], << Frame("Reopen", epoch[p]) >>)
         /\ UNCHANGED << epoch, roster, acks >>

RosterChanged(p) ==
    /\ phase[p] = "freezing"
    /\ view[p] # roster[p]
    /\ AbortRound(p)
    /\ UNCHANGED << world, reader, hand, held, round, toInvite, open, acked, joined, seated,
                    broke, gaveUpLive, budgets >>

FreezeTimeout(p) ==
    /\ phase[p] = "freezing"
    /\ Fault("freezeTimeout")
    /\ AbortRound(p)
    /\ UNCHANGED << world, reader, hand, held, round, toInvite, open, acked, joined, seated,
                    broke, gaveUpLive >>

\* Every member has acknowledged.
Decide(p) ==
    /\ phase[p] = "freezing"
    /\ roster[p] \ {p} \subseteq acks[p]
    /\ toInvite' = [toInvite EXCEPT ![p] = roster[p] \ {p}]
    /\ acks' = [acks EXCEPT ![p] = {}]
    /\ phase' = [phase EXCEPT ![p] = IF CommitsFirst(p) THEN "inviting" ELSE "opening"]
    /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, open, acked, joined,
                    seated, broke, gaveUpLive, budgets >>

\* `Commit` goes out one member at a time, so start() can be cancelled half way through it.
Invite(p, q) ==
    /\ phase[p] = "inviting"
    /\ q \in toInvite[p]
    /\ Send(p, {q}, << Frame("Commit", epoch[p]) >>)
    /\ toInvite' = [toInvite EXCEPT ![p] = @ \ {q}]
    /\ phase' = [phase EXCEPT ![p] =
            IF toInvite[p] # {q} THEN @ ELSE IF CommitsFirst(p) THEN "opening" ELSE "hosting"]
    /\ UNCHANGED << world, reader, hand, held, round, epoch, roster, acks, open, acked, joined,
                    seated, broke, gaveUpLive, budgets >>

\* The room becomes the one that reads, and takes what the one reader held for it.
TakeSeam(p) ==
    /\ reader' = [reader EXCEPT ![p] = IF OneReader(p) THEN "one" ELSE "room"]
    /\ open' = [open EXCEPT ![p] = TRUE]
    /\ held' = [held EXCEPT ![p] = [s \in Peers |-> NoFrame]]

\* The room opens. A build that has not read the key yet may take any time to get here.
OpenRoom(p) ==
    /\ phase[p] = "opening"
    /\ reader[p] \in {"none", "one"}
    /\ TakeSeam(p)
    /\ phase' = [phase EXCEPT ![p] = IF CommitsFirst(p) THEN "hosting" ELSE "inviting"]
    /\ Send(p, {s \in Peers : held[p][s].k = "Hello"}, << Frame("Challenge", 0) >>)
    /\ UNCHANGED << world, hand, round, epoch, roster, acks, toInvite, acked, joined, seated,
                    broke, gaveUpLive, budgets >>

-----------------------------------------------------------------------------
(* The member: `awaitRoom()`.                                              *)

\* Acknowledge the elected host's latched Freeze. The wait for its Commit may time out at any moment,
\* so a member may move to another host's Freeze at once, or acknowledge this one again.
Acknowledge(p, q) ==
    /\ phase[p] = "waiting"
    /\ q \in view[p] \ {p}
    /\ AckGate => q = Elected(p)
    /\ round[p][q].k = "Freeze"
    /\ LET ack == << q, round[p][q].e >> IN
       /\ IF acked[p] = ack THEN Fault("commitTimeout") ELSE UNCHANGED budgets
       /\ acked' = [acked EXCEPT ![p] = ack]
       /\ Send(p, {q}, << Frame("FreezeAck", round[p][q].e) >>)
    /\ UNCHANGED << phase, world, reader, hand, held, round, epoch, roster, acks, toInvite, open,
                    joined, seated, broke, gaveUpLive >>

ReadCommit(p) ==
    /\ phase[p] = "waiting"
    /\ acked[p] # NoAck
    /\ round[p][acked[p][1]] = Frame("Commit", acked[p][2])
    /\ phase' = [phase EXCEPT ![p] = "joining"]
    /\ joined' = [joined EXCEPT ![p] = acked[p][1]]
    /\ acked' = [acked EXCEPT ![p] = NoAck]
    /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks, toInvite, open,
                    seated, broke, gaveUpLive, budgets >>

\* The one Hello a joiner ever says. The code broadcasts it to everyone it can reach.
SayHello(p) ==
    /\ phase[p] = "joining"
    /\ reader[p] \in {"none", "one"}
    /\ Send(p, IF HelloToAll THEN Peers ELSE {joined[p]}, << Frame("Hello", 0) >>)
    /\ phase' = [phase EXCEPT ![p] = "helloed"]
    /\ UNCHANGED << world, reader, hand, held, round, epoch, roster, acks, toInvite, open, acked,
                    joined, seated, broke, gaveUpLive, budgets >>

\* The joiner's room starts reading, after its Hello has gone: `SeamRoom.runMainLoop`.
JoinerReads(p) ==
    /\ phase[p] = "helloed"
    /\ TakeSeam(p)
    /\ phase' = [phase EXCEPT ![p] = "inRoom"]
    /\ seated' = [s \in Peers |->
            IF held[p][s].k = "Challenge" /\ Admits(s, p) THEN seated[s] \cup {p} ELSE seated[s]]
    /\ UNCHANGED << world, net, hand, round, epoch, roster, acks, toInvite, acked, joined, broke,
                    gaveUpLive, budgets >>

\* Everyone else has gone.
Drained(p) ==
    /\ phase[p] = "waiting"
    /\ view[p] = {p}
    /\ phase' = [phase EXCEPT ![p] = "torn"]
    /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks, toInvite, open,
                    acked, joined, seated, broke, gaveUpLive, budgets >>

-----------------------------------------------------------------------------
(* Heartbeats. A lobby answers pings while it is read, and a room answers  *)
(* only a member it has admitted. So a host goes quiet for a member that   *)
(* is still waiting for its Commit in two places, and both can last: while *)
(* it reads its key with the lobby's reader stopped, and while the Commit  *)
(* broadcast stalls behind an open room. #4334's lobby answers until the   *)
(* broadcast has ended. A member whose Commit is already on its way is     *)
(* left out: it reads that first.                                          *)

Silent(p, q) == ~Up(p, q) \/ phase[q] \in {"stuck", "torn"}
OpeningUnread(q) == phase[q] = "opening" /\ reader[q] = "none"
KeyReadUnanswered(q) == OpeningUnread(q) /\ ~KeyFirst(q)
CommitUnanswered(q) == phase[q] = "inviting" /\ reader[q] = "room"

MemberGivesUp(p) ==
    /\ phase[p] = "waiting"
    /\ LET q == Elected(p)
           live == Up(p, q) /\ p \in toInvite[q] /\ (KeyReadUnanswered(q) \/ CommitUnanswered(q))
       IN
       /\ q # p
       /\ Silent(p, q) \/ live
       /\ gaveUpLive' = (gaveUpLive \/ live)
    /\ phase' = [phase EXCEPT ![p] = "torn"]
    /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks, toInvite, open,
                    acked, joined, seated, broke, budgets >>

HostGivesUp(p) ==
    /\ phase[p] \in {"readingKey", "freezing"}
    /\ \E q \in view[p] \ {p} : Silent(p, q) \/ OpeningUnread(q)
    /\ phase' = [phase EXCEPT ![p] = "torn"]
    /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks, toInvite, open,
                    acked, joined, seated, broke, gaveUpLive, budgets >>

-----------------------------------------------------------------------------
(* Faults.                                                                 *)

\* p's seam closes. Nothing reads what was sent to it, and the others find out when they find out.
Close(p) ==
    /\ closed' = closed \cup {p}
    /\ phase' = [phase EXCEPT ![p] = "gone"]
    /\ reader' = [reader EXCEPT ![p] = "none"]
    /\ hand' = [hand EXCEPT ![p] = EmptyHand]
    /\ held' = [held EXCEPT ![p] = [s \in Peers |-> NoFrame]]
    /\ net' = [s \in Peers |-> [net[s] EXCEPT ![p] = << >>]]
    /\ round' = [round EXCEPT ![p] = [s \in Peers |-> NoFrame]]
    /\ acks' = [acks EXCEPT ![p] = {}]
    /\ toInvite' = [toInvite EXCEPT ![p] = {}]
    /\ acked' = [acked EXCEPT ![p] = NoAck]
    /\ UNCHANGED << view, links, wasCut, epoch, roster, open, joined, seated, gaveUpLive >>

\* A room never opened, so the lobby has the seam again. An old host has no way back from there.
BackToLobby(p) ==
    /\ phase' = [phase EXCEPT ![p] = IF Build(p) = "commitFirst" THEN "stuck" ELSE "idle"]
    /\ reader' = [reader EXCEPT ![p] =
            CASE OneReader(p) -> "one"
              [] Build(p) = "commitFirst" -> "none"
              [] OTHER -> "lobby"]
    /\ hand' = IF OneReader(p) THEN hand ELSE [hand EXCEPT ![p] = EmptyHand]
    /\ broke' = [broke EXCEPT ![p] = @ \/ CommitsFirst(p)]
    /\ UNCHANGED << world, net, held, round, epoch, roster, acks, toInvite, open, acked, joined,
                    seated, gaveUpLive >>

\* The call to start() is cancelled.
CancelStart(p) ==
    /\ Fault("cancel")
    /\ \/ /\ phase[p] \in {"readingKey", "freezing"}
          /\ phase' = [phase EXCEPT ![p] = "idle"]
          /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks, toInvite,
                          open, acked, joined, seated, broke, gaveUpLive >>
       \/ phase[p] = "opening" /\ BackToLobby(p)
       \/ /\ phase[p] = "inviting"
          /\ IF CommitsFirst(p)
             THEN \* the lobby is still reading, but some members may hold a Commit
                  /\ phase' = [phase EXCEPT ![p] = "idle"]
                  /\ broke' = [broke EXCEPT ![p] = TRUE]
                  /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks,
                                  toInvite, open, acked, joined, seated, gaveUpLive >>
             ELSE Close(p) /\ UNCHANGED broke

\* The device key can't be read, or the room can't open.
OpenFails(p) ==
    /\ Fault("openFail")
    /\ \/ phase[p] = "opening" /\ reader[p] \in {"none", "one"} /\ BackToLobby(p)
       \/ /\ phase[p] = "readingKey"
          /\ phase' = [phase EXCEPT ![p] = "idle"]
          /\ UNCHANGED << world, net, reader, hand, held, round, epoch, roster, acks, toInvite,
                          open, acked, joined, seated, broke, gaveUpLive >>

\* The user closes the app's lobby or room.
Leave(p) ==
    /\ Fault("leave")
    /\ p \notin closed
    /\ phase[p] # "stuck"
    /\ Close(p)
    /\ UNCHANGED broke

Lose(lost) ==
    /\ lost \cap links # {}
    /\ links' = links \ lost
    /\ wasCut' = wasCut \cup (lost \cap links)
    /\ UNCHANGED << phase, view, closed, net, reader, hand, held, round, epoch, roster, acks,
                    toInvite, open, acked, joined, seated, broke, gaveUpLive >>

\* One link goes, for good.
Cut(p, q) == Fault("cut") /\ p < q /\ Up(p, q) /\ Lose({Link(p, q)})

\* A phone loses its network, and so all its links. It may come back.
LinksOf(p) == {Link(p, q) : q \in Peers \ {p}}
Offline(p) == Fault("offline") /\ p \notin closed /\ Lose(LinksOf(p))

\* It comes back. What was on its way may have been lost with the old connections.
ComeBack(p) ==
    /\ nHeal < MaxHeals
    /\ nHeal' = nHeal + 1
    /\ LinksOf(p) \cap links = {}
    /\ links' = links \cup LinksOf(p)
    /\ \/ UNCHANGED net
       \/ net' = [s \in Peers |-> [q \in Peers |-> IF p \in {s, q} THEN << >> ELSE net[s][q]]]
    /\ UNCHANGED << phase, view, closed, wasCut, reader, hand, held, round, epoch, roster, acks,
                    toInvite, open, acked, joined, seated, broke, gaveUpLive,
                    nFault >>

\* p's seam drops q from `peers`, or takes it back.
Notice(p, q) ==
    /\ p # q
    /\ p \notin closed
    /\ (q \in view[p]) # Up(p, q)
    /\ view' = [view EXCEPT ![p] = IF Up(p, q) THEN @ \cup {q} ELSE @ \ {q}]
    /\ held' = IF Up(p, q) THEN held ELSE [held EXCEPT ![p][q] = NoFrame]
    /\ UNCHANGED << phase, closed, links, wasCut, net, reader, hand, round, epoch, roster, acks,
                    toInvite, open, acked, joined, seated, broke, gaveUpLive, budgets >>

-----------------------------------------------------------------------------

\* What the code does without being made to. Each of these is fair.
Progress(p) ==
    \/ KeyRead(p) \/ Act(p) \/ StopLobbyReader(p) \/ Decide(p) \/ OpenRoom(p) \/ ReadCommit(p)
    \/ SayHello(p) \/ JoinerReads(p) \/ RosterChanged(p)

Next ==
    \/ \E p \in Peers :
        \/ Progress(p) \/ Start(p) \/ FreezeTimeout(p) \/ Drained(p)
        \/ MemberGivesUp(p) \/ HostGivesUp(p)
        \/ CancelStart(p) \/ OpenFails(p) \/ Leave(p) \/ Offline(p) \/ ComeBack(p)
    \/ \E p, q \in Peers :
        \/ Take(p, q) \/ Read(p, q) \/ Invite(p, q) \/ Acknowledge(p, q)
        \/ Notice(p, q) \/ Cut(p, q)

Fairness ==
    /\ \A p \in Peers :
        /\ WF_vars(KeyRead(p)) /\ WF_vars(Act(p)) /\ WF_vars(StopLobbyReader(p)) /\ WF_vars(Decide(p))
        /\ WF_vars(OpenRoom(p)) /\ WF_vars(ReadCommit(p)) /\ WF_vars(SayHello(p))
        /\ WF_vars(JoinerReads(p)) /\ WF_vars(RosterChanged(p))
    /\ \A p, q \in Peers : WF_vars(Take(p, q)) /\ WF_vars(Read(p, q)) /\ WF_vars(Invite(p, q))

Spec == Init /\ [][Next]_vars
FairSpec == Spec /\ Fairness

-----------------------------------------------------------------------------
(* Properties.                                                             *)

TypeOK ==
    /\ phase \in [Peers -> Phases]
    /\ view \in [Peers -> SUBSET Peers]
    /\ closed \subseteq Peers
    /\ reader \in [Peers -> {"lobby", "none", "room", "one"}]
    /\ open \in [Peers -> BOOLEAN]
    /\ joined \in [Peers -> Peers \cup {Nobody}]
    /\ seated \in [Peers -> SUBSET Peers]
    /\ \A p \in Peers : p \in view[p]
    /\ \A p \in Peers : reader[p] = "room" => open[p]
    /\ \A p \in Peers : reader[p] = "none" => hand[p] = EmptyHand

\* Safety: no member sits in two open rooms, so two peers never host the same member.
OneHost ==
    \A p, q \in Peers : p # q /\ IsHostRoom(p) /\ IsHostRoom(q) => seated[p] \cap seated[q] = {}

\* Liveness: a member that reads a host's Commit is admitted by that host. The only excuses are its
\* own: it left, the host left, their link was cut, or an old host's start() ended with no room.
\* Another member leaving or giving up is no excuse, and neither is a failed start before a good one.
Excused(m, h) ==
    \/ m \in closed \/ h \in closed
    \/ Link(m, h) \in wasCut
    \/ broke[h]
Admitted ==
    \A m \in Peers : (joined[m] # Nobody) ~> (joined[m] # Nobody /\
                        (m \in seated[joined[m]] \/ Excused(m, joined[m])))

\* Nothing slow on the host's side costs it a member: neither its key read nor its Commit broadcast.
NoneGivesUpOnALiveHost == ~gaveUpLive

-----------------------------------------------------------------------------
(* Witnesses: each says a state is never reached, so TLC must violate it.  *)

HelloIn(p) ==
    \/ hand[p].f.k = "Hello"
    \/ \E s \in Peers : held[p][s].k = "Hello" \/ \E i \in DOMAIN net[s][p] : net[s][p][i].k = "Hello"

\* Both members are in the host's room.
ReachAllSeated == seated[1] # {2, 3}
\* Two peers have a room open at once, each as host: where OneHost could fail.
ReachTwoHosts == ~(\E p, q \in Peers : p # q /\ IsHostRoom(p) /\ IsHostRoom(q))
\* ...and one of them has a member in it.
ReachTwoHostsOneSeated ==
    ~(\E p, q \in Peers : p # q /\ IsHostRoom(p) /\ IsHostRoom(q) /\ seated[p] # {})
\* A Hello is at an elected host whose round is won and whose room is not open.
ReachHelloBeforeRoom == ~(\E p \in Peers : phase[p] \in {"inviting", "opening"} /\ ~open[p] /\ HelloIn(p))
\* A Challenge is at a member whose room is not reading yet.
ReachChallengeBeforeRoom ==
    ~(\E p, s \in Peers : phase[p] = "helloed" /\
        (held[p][s].k = "Challenge" \/ \E i \in DOMAIN net[s][p] : net[s][p][i].k = "Challenge"))
\* A start() failed or was cancelled, and a later one admitted both members.
ReachSecondStart == ~(nFault > 0 /\ closed = {} /\ wasCut = {} /\ seated[1] = {2, 3})
=============================================================================
