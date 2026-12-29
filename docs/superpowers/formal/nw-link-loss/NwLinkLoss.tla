---------------------------- MODULE NwLinkLoss ----------------------------
(* Links that fail, redials, and the order of frames in NwSeam (#4368). README.md says which function each
   action stands for, how to run this, and what it leaves out.
   Two peers, a and b, and up to three links between them. A link's number is its nonce, and links open
   in any order. Peer a sends Msgs frames of two pieces each; b only reads. Heartbeats are not frames
   here: an end "hears heartbeats" on a link for as long as the link is up and is the far end's live one.
   Time is abstract: a timer is an action that may happen whenever its condition holds.               *)
EXTENDS Naturals, Sequences, FiniteSets
CONSTANTS
  Links,        \* the nonces, e.g. {1, 2, 3}
  M,            \* how many frames a sends
  MaxFail,      \* how many links may fail by themselves
  Drain,        \* "anyHeard": anything heard restarts the drain bound | "f1": only a frame in progress extends it
  Hold,         \* "nonce" (as first reviewed) | "genLocal" (F2: each end's own eviction count, then nonce)
                \* | "liveWaits" (the merged code: the live link waits for every draining link; the nonce orders those)
                \* | "main" (the live link waits for every draining link; a draining link never waits)
                \* | "numbered" (every frame carries its number, and b delivers in number order)
                \* | "genWire" (both ends' counts, carried in the hellos, then nonce)
                \* | "ranked" (#4572: as "liveWaits", but the draining links are ordered by Dedup's rank)
  Cap,          \* TRUE: a replaced link that holds back its winner may be cut off (replacementBound)
  Mutant,       \* "none" | "dropChain": a second replacement does not re-point the oldest link at the new winner
                \* With Queue = "peer", one rule of the design broken: see README.md, *The rigs*
  RefuseStale,  \* TRUE: an end refuses a link whose hello it wrote before it last evicted the peer
  EvictCuts,    \* TRUE: an end that evicts the peer cuts its draining links before it takes a new link
  Stalls,       \* TRUE: a dead live link may be found by the stall timer, which refuses the peer for a back-off
  StartMark,    \* numbered: a link's first write says the lowest number that may come on it
  GapBound,     \* numbered: a frame held above a gap may be let go at any time, by a timer
  ResendLast,   \* numbered: a frame whose last piece was handed over is sent again too
  OneSided,     \* FALSE: no link is resolved while one end has evicted more often than the other. Safety rows only.
  LateHello,    \* TRUE: b may read data on one link before the hello on another that a has already used
  WaitBye,      \* TRUE: a link's writer waits for the far end's goodbye on each link it replaced
  Silent,       \* TRUE: an end may never learn of a link that died by itself, unless it has something to write on it
  Redial,       \* TRUE: a link that both ends have forgotten may open again, any number of times
  Prompt,       \* TRUE: no end loses a race for ever. A hello is read before a drain bound runs out, a close that the
                \* far end made is heard before the next dial, and a hello that can be read time and again is read.
  Dedup,        \* which link the duplicate-dial rule keeps. "asHold": the nonce, or under genWire the counts
                \* | "count": both ends' eviction counts from the hellos, then the nonce, whatever the hold
                \* | "links": as "count", but each end counts every link to the peer that it has let go
                \* | "quiet": the nonce, but the newer link if the older one is silent | "cutBoth": the nonce, and
                \*   an end whose refused link ends with no goodbye from the far end lets the link it kept go too
                \* | "trust": LinkRank as it is since #4842. An end says the number of its live link, or of the last one it lost,
                \*   and whether it trusts none. The link's number is the later of the two, and one more if either trusts none.
                \*   Only with Tell = "second", Late = "wait" and no Redial
  Restarts,     \* TRUE: b may start again once, as a new process. Its links die and a hears nothing of it
  Run,          \* a run number in b's hello, ranked before the counts. "none" | "rises": the new run's is the
                \* higher | "fell": the new run's is the lower, as when its clock went backwards
  Echo,         \* TRUE: a's hello says the highest count it has read from b, and b moves its count past that
  Lie,          \* TRUE: a may put any number in that echo
  Tell,         \* when an end's count on a link is written, and so whether its writer can know who reads it.
                \* "open": both ends at the open, each knowing its reader: what the code cannot do
                \* | "blind": at the open, but only the dialler knows its reader. The acceptor's hello has no count
                \* | "dialFirst": the dialler at the open, the acceptor once it has read the dialler's hello
                \* | "second": no count in the hello. Each end sends it in a second frame, once it has read a hello
                \* | "seam": at the open, one count for the whole seam, raised by any drop. The echo is a frame of its own
                \* | "late": the seam's count, read at the open and sent in a second frame, as "second" is. The echo goes with it
  Late,         \* "second" and "late" only. "wait": a link resolves once the far end's count is read | "first": at once if there
                \* is no other link, else when the counts of both links are read | "low": as "first", but only the new
                \* link's count is waited for, and a count not read is the lowest
  Guess,        \* TRUE: the dialler may be wrong about whom it dials, and write any count
  Third,        \* TRUE, "seam": an end may drop some third peer at any time, which raises its count
  Queue,        \* "link": NwOutbox, a queue for each link | "peer": #4572 step 5, one queue and one writer for the peer
  CloseWaits,   \* "peer": a link whose goodbyes are both through is closed once b has read all of a's. FALSE: at once
  Leftover,     \* "peer": what had arrived on a link when b let it go. "none": it is thrown away. Else the app still gets it:
                \* "cut": from a replaced link | "live": from the live link, with which a leaves b's peers | "both"
  TailWaits,    \* TRUE: until the app has all of it, newer links' frames wait, however the link ended
  Doubt,        \* may an end dial while it has the peer on a live link, which it doubts? "never" | "dead": if that link is dead,
                \* which it cannot know | "once": as "dead", and each end is wrong about a healthy one once | "always": at any time
  DoubtCounts,  \* TRUE: it counts a drop before it dials like that, so that the new link outranks the one it doubts
  OpenWaits,    \* "never" | "opening": when a link opens at b, its frames wait for every link on which b's Open is out and
                \* a's is unread, for a may have written there first | "data": as l brings its first frame, its frames wait for
                \* every link of which that is true then | "timed": as "data", but b may give up at any time
  Prune,        \* what a search leaves out, so that it gets deep with three links. "none" | "late" and "later": see Kept
  Watch         \* a loss tag, for NeverLostAs
Peers == {"a", "b"}
Msgs == 1..M
Other(p) == IF p = "a" THEN "b" ELSE "a"
Bye == <<0, 0>>
VARIABLES
  opened, alive, cutBy, fails,          \* the links themselves; cutBy says why a link went, for the loss tags
  mgen,                                 \* each end's eviction count when it wrote its hello on a link
  conns, res, lgen, win, drn, gen, refusing, saidBye, heardBye,   \* each end's registry
  byeToA, wire,                         \* in flight: b's goodbyes, and a's pieces and goodbyes, per link
  queue, started, out, follows, follower, ended, next,            \* a's NwOutbox for each link
  partial, awaiting, held, got, seen,   \* b's framer, ordering hold, what it delivered, the highest number on each link
  excuse,                               \* ghost: why a frame may be lost
  kept, suspect,                        \* the links each end refused in favour of an older one; cutBoth's verdict
  shared,                               \* ghost, with Redial: the links that both ends have had as their live one
  runb, lrun,                           \* which run of b this is, and which run wrote b's hello on a link
  hi, mecho,                            \* Echo: the highest count a has read from b, and a's echo of it on a link
  rounds,                               \* ghost: how often a has kept a link of b's dead run over one of its live run
  sc, said,                             \* Tell # "open": each end's count, and the count it wrote on a link
  dial, wr, hw,                         \* who dialled a link, where each end has written its count, and where that arrived
  pq, hl,                               \* Queue = "peer": the peer's queue, and the link that its writer is on
  tail,                                 \* Leftover: frames that b has still to deliver from links it has let go
  after,                                \* ghost, ~CloseWaits: where a had read b's goodbye before it said its own
  behind,                               \* OpenWaits: <<l, x>>, the frames of l wait until b has x open, or has let it go. <<l, 0>>: l has brought a frame
  fgt, mfgt                             \* "links": how many links each end has let go, and that count in its hello on a link
pv == <<pq, hl, tail, after, behind>>
\* What forgetting a link changes.
rv == <<pv, conns, win, drn, gen, awaiting, held, got, seen, partial, wire, queue, started, out, follows, follower, ended, excuse>>
rs == <<runb, lrun, hi, mecho, rounds, said, dial, wr, hw>>
nr == <<kept, suspect, mfgt, shared, rs>>
nv == <<nr, fgt, sc>>
ov == <<opened, fails, mgen, res, lgen, refusing, saidBye, heardBye, byeToA, next, nr>>
vars == <<rv, ov, alive, cutBy, fgt, sc>>
outbox == <<queue, started, out, follows, follower, ended>>
hold == <<awaiting, held, got, seen>>

Init ==
  /\ opened = {} /\ alive = {} /\ cutBy = [l \in Links |-> "none"] /\ fails = 0
  /\ mgen = [p \in Peers |-> [l \in Links |-> 0]] /\ lgen = [p \in Peers |-> [l \in Links |-> 0]]
  /\ conns = [p \in Peers |-> {}] /\ res = [p \in Peers |-> {}] /\ win = [p \in Peers |-> 0]
  /\ drn = [p \in Peers |-> {}] /\ gen = [p \in Peers |-> 0] /\ refusing = [p \in Peers |-> FALSE]
  /\ saidBye = [p \in Peers |-> {}] /\ heardBye = [p \in Peers |-> {}]
  /\ byeToA = {} /\ wire = [l \in Links |-> <<>>]
  /\ queue = [l \in Links |-> <<>>] /\ started = [l \in Links |-> 0] /\ out = [l \in Links |-> 0]
  /\ follows = [l \in Links |-> 0] /\ follower = [l \in Links |-> 0] /\ ended = {} /\ next = 1
  /\ partial = [l \in Links |-> 0] /\ seen = [l \in Links |-> 0] /\ awaiting = {} /\ held = <<>> /\ got = <<>>
  /\ excuse = [m \in Msgs |-> {}]
  /\ kept = [p \in Peers |-> {}] /\ suspect = [p \in Peers |-> 0]
  /\ runb = 0 /\ lrun = [l \in Links |-> 0] /\ hi = 0 /\ mecho = [l \in Links |-> 0] /\ rounds = 0
  /\ sc = [p \in Peers |-> 0] /\ said = [p \in Peers |-> [l \in Links |-> 0]] /\ dial = [l \in Links |-> "a"]
  /\ wr = [p \in Peers |-> {}] /\ hw = [p \in Peers |-> {}]
  /\ pq = <<>> /\ hl = 0 /\ tail = <<>> /\ after = {} /\ behind = {}
  /\ shared = {} /\ fgt = [p \in Peers |-> 0] /\ mfgt = [p \in Peers |-> [l \in Links |-> 0]]

\* The two counts in a link's hellos, added: evictions of the peer, or under "links" every link to it let go.
G(x) == IF Dedup = "links" THEN mfgt["a"][x] + mfgt["b"][x] ELSE mgen["a"][x] + mgen["b"][x]
\* Tell # "open". Cnt: p's count on x, as q has it. One that q has not read is below every count.
Low == 0 - 3
Cnt(q, p, x) == IF x \in hw[p] \/ (p = q /\ x \in wr[p]) THEN said[p][x] ELSE Low
\* "trust": said is twice the number, and one more if that end trusts no link. A rank is one number: the link's number, then the nonce.
RankT(x) == LET n == [p \in Peers |-> said[p][x] \div 2]
                m == IF n["a"] > n["b"] THEN n["a"] ELSE n["b"]
            IN 4 * (m + IF \E p \in Peers : said[p][x] % 2 = 1 THEN 1 ELSE 0) + 4 - x
GG(q, x) == IF Dedup = "trust" THEN RankT(x) ELSE IF Tell = "open" THEN G(x) ELSE Cnt(q, "a", x) + Cnt(q, "b", x)
RunNum(x) == IF Run = "rises" THEN lrun[x] ELSE IF Run = "fell" THEN 1 - lrun[x] ELSE 0
\* ---- the order of links. Earlier(p, d, l): p believes the far end wrote on d before it wrote on l.
Earlier(p, d, l) ==
  CASE Hold \in {"nonce", "numbered"} -> d > l
    \* the live link is the newest, and the nonce orders the draining links among themselves
    [] Hold \in {"liveWaits", "main"} -> IF p = "b" /\ win["b"] \in {d, l} THEN l = win["b"] ELSE d > l
    [] Hold = "ranked" -> IF p = "b" /\ win["b"] \in {d, l} THEN l = win["b"]
                          ELSE GG(p, d) < GG(p, l) \/ (GG(p, d) = GG(p, l) /\ d > l)
    [] Hold = "genLocal" -> lgen[p][d] < lgen[p][l] \/ (lgen[p][d] = lgen[p][l] /\ d > l)
    [] Hold = "genWire" -> G(d) < G(l) \/ (G(d) = G(l) /\ d > l)
\* The dedup: does l replace the live link w? Under genLocal both are of p's current count, so it is the nonce.
Beats(p, l, w) ==
  CASE Dedup = "asHold" -> IF Hold = "genWire" THEN Earlier(p, w, l) ELSE l < w
    [] Dedup \in {"count", "links", "trust"} -> \/ RunNum(l) > RunNum(w)
                                                \/ RunNum(l) = RunNum(w) /\ (GG(p, w) < GG(p, l) \/ (GG(p, w) = GG(p, l) /\ l < w))
    [] OTHER -> l < w
\* "quiet": may p judge that nothing has come on its live link w for a while? A dead link is silent. So is a healthy
\* one that is idle, since nothing on the wire keeps a link talking: then p may judge either way.
QuietSays(p, w) ==
  IF Dedup # "quiet" \/ w = 0 THEN {FALSE}
  ELSE IF w \notin alive THEN {TRUE}
  ELSE IF (IF p = "b" THEN wire[w] # <<>> \/ partial[w] # 0 ELSE w \in byeToA) THEN {FALSE} ELSE BOOLEAN
\* "main": only the live link's frames ever wait, as before #4368
\* A link whose frames wait keeps its place before the newer ones, however it ended. hs: what is held.
MustWaitB(l, aw, bh, hs) == \/ (Hold = "main" => l = win["b"]) /\ \E d \in aw \ {l} : Earlier("b", d, l)
                            \/ \E x \in Links : <<l, x>> \in bh
                            \/ \E i \in DOMAIN hs : LET d == hs[i][1] IN d # l /\ (\E x \in Links : <<d, x>> \in bh) /\ Earlier("b", d, l)
MustWait(l, aw) == MustWaitB(l, aw, behind, held)
\* The links on which a may have written, for all that b knows: b's Open is out there, and a's is unread.
Opening(l) == ((conns["b"] \ res["b"]) \ {l}) \cap (IF Tell = "open" THEN Links ELSE wr["b"])
\* b has a frame from l. "data", "timed": the first one fixes what l's frames wait for.
AtFrame(l) == IF OpenWaits \in {"data", "timed"} /\ <<l, 0>> \notin behind
              THEN behind \cup {<<l, x>> : x \in Opening(l) \cup {0}} ELSE behind
\* What b holds and need hold no longer. It goes to the app before anything else does.
ReadyHeld == OpenWaits # "never" /\ \E i \in DOMAIN held : ~MustWait(held[i][1], awaiting)
Rank(l) == Cardinality({d \in Links \ {l} : Earlier("b", d, l)})
Keep(aw) == SelectSeq(held, LAMBDA f : MustWait(f[1], aw))
Flush(aw) ==  \* OrderingHold.takeReady: what need wait no longer, in the order the peer wrote it
  LET rdy == SelectSeq(held, LAMBDA f : ~MustWait(f[1], aw))
      R(r) == SelectSeq(rdy, LAMBDA f : Rank(f[1]) = r)
      all == R(0) \o R(1) \o R(2)
  IN [i \in DOMAIN all |-> all[i][2]]
Range(s) == {s[i] : i \in DOMAIN s}
Num == Hold = "numbered"
KeepH(aw) == IF Num THEN held ELSE Keep(aw)
FlushH(aw) == IF Num THEN <<>> ELSE Flush(aw)
\* ---- numbered: b delivers in number order, and holds a frame above a gap while a link might still bring the gap
Hw == IF got = <<>> THEN 0 ELSE got[Len(got)]
HeldNums == {held[i][2] : i \in DOMAIN held}
MinHeld == CHOOSE m \in HeldNums : \A n \in HeldNums : m <= n
\* A link's numbers only rise. So it may bring a number below mn only if it has shown nothing that high yet.
Might(x, mn) == x \notin heardBye["b"] /\ (seen[x] < mn - 1 \/ (partial[x] # 0 /\ partial[x] < mn))

\* ---- Queue = "peer" (#4572, step 5). started[l] and out[l] are then the frame that a link is in the middle of, and how
\* many of its pieces were offered. It is the writer's frame, unless the peer has left a's peers since: then the link
\* finishes it by itself, and it is excused as "lastLink".
Peer == Queue = "peer"
Rest(s) == SubSeq(s, 2, Len(s))
\* Causes that excuse nothing. "quiet": a ended the link when all it had written was read, so no frame may be lost.
\* "byeRead": b ended it on reading a's goodbye, which comes last.
Adm(c) == IF c \in {"quiet", "byeRead"} THEN {} ELSE {c}
Writers(l) == started[l] # 0 /\ "lastLink" \notin excuse[started[l]]
\* Has b still to read data of a's? a goes by b's reports, so it learns this late. It never thinks it too early.
Unread(l) == \E i \in DOMAIN wire[l] : wire[l][i][2] # 0
\* a forgets l: the frame that the writer has in hand there goes back to the front, unless its last piece was offered.
\* If l was the live link, the peer leaves a's peers, and its queue and its writer end in the same step.
PeerForget(l) ==
  LET m == started[l]
      again == Writers(l) /\ (out[l] < 2 \/ ResendLast) /\ Mutant # "noResend"
      inHand == {started[x] : x \in {y \in Links : Writers(y)}}
  IN IF win["a"] = l
     THEN /\ pq' = IF Mutant = "oldFrames" THEN pq ELSE <<>>
          /\ hl' = 0
          /\ started' = [x \in Links |-> IF x = l \/ out[x] = 0 THEN 0 ELSE started[x]] /\ out' = [out EXCEPT ![l] = 0]
          /\ excuse' = [n \in Msgs |-> excuse[n] \cup (IF n \in Range(pq) \cup inHand THEN {"lastLink"} ELSE {})]
     ELSE /\ pq' = IF again THEN <<m>> \o pq ELSE pq
          /\ hl' = IF hl = l THEN 0 ELSE hl
          /\ started' = [started EXCEPT ![l] = 0] /\ out' = [out EXCEPT ![l] = 0]
          /\ excuse' = [n \in Msgs |-> excuse[n] \cup (IF n = m /\ Writers(l) /\ ~again /\ out[l] = 2 THEN {"lastPiece"} ELSE {})]

\* ---- p forgets link l: forgetConnLocked, the end of its drain, the eviction if it was the live link
Remove(p, l, cut) ==
  LET evict == win[p] = l
      aw2 == awaiting \ {l}
      f == follower[l]
      fLive == f # 0 /\ f \notin ended
      unfinished == started[l] # 0 /\ (out[l] < 2 \/ ResendLast)
      tag == IF evict \/ win[p] = 0 THEN {"lastLink"} ELSE IF lgen[p][l] < gen[p] THEN {"orphanDrain"} ELSE {}
      dropped == Range(queue[l]) \cup (IF started[l] # 0 /\ ~(unfinished /\ fLive) THEN {started[l]} ELSE {})
      why(m) == IF m = started[l] /\ out[l] = 2 /\ fLive THEN {"lastPiece"} ELSE tag
  IN
  /\ conns' = [conns EXCEPT ![p] = @ \ {l}] /\ drn' = [drn EXCEPT ![p] = @ \ {l}]
  /\ win' = [win EXCEPT ![p] = IF evict THEN 0 ELSE @] /\ gen' = [gen EXCEPT ![p] = IF evict THEN @ + 1 ELSE @]
  /\ fgt' = [fgt EXCEPT ![p] = IF Dedup = "links" THEN @ + 1 ELSE @]
  /\ sc' = [sc EXCEPT ![p] = IF ~evict \/ Tell = "open" THEN @ ELSE IF Dedup = "trust" THEN RankT(l) ELSE @ + 1]
  /\ IF p = "b"
     THEN /\ partial' = [partial EXCEPT ![l] = 0] /\ wire' = [wire EXCEPT ![l] = <<>>]
          /\ seen' = [seen EXCEPT ![l] = 0]
          \* Leftover: the first n of the whole frames on the wire had arrived, and are still to be delivered.
          \* Not from a link that b never opened: nobody reads that one
          /\ LET whole == SelectSeq(wire[l], LAMBDA x : x[2] = 2) IN
             \E n \in (IF l \in res["b"] /\ Leftover \in {"both", IF evict THEN "live" ELSE "cut"} THEN 0..Len(whole) ELSE {0}) :
             LET aw == IF TailWaits /\ n > 0 THEN awaiting \cup {l} ELSE aw2 IN
               /\ awaiting' = aw /\ held' = KeepH(aw) /\ got' = got \o FlushH(aw)
               /\ tail' = tail \o [i \in 1..n |-> <<l, whole[i][1]>>]
               /\ excuse' = [m \in Msgs |-> excuse[m] \cup
                               (IF \E i \in DOMAIN whole : i > n /\ whole[i][1] = m THEN Adm(cut) ELSE {})]
          /\ behind' = {b \in behind : b[2] # l} /\ UNCHANGED <<outbox, pq, hl, after>>
     ELSE IF Peer
     THEN PeerForget(l) /\ ended' = ended \cup {l} /\ UNCHANGED <<queue, follows, follower, tail, after, behind, partial, wire, hold>>
     ELSE \* NwOutbox.end
          /\ ended' = ended \cup {l} /\ started' = [started EXCEPT ![l] = 0] /\ out' = [out EXCEPT ![l] = 0]
          /\ queue' = IF unfinished /\ fLive THEN [queue EXCEPT ![l] = <<>>, ![f] = <<started[l]>> \o @]
                      ELSE [queue EXCEPT ![l] = <<>>]
          /\ follows' = IF f # 0 THEN [follows EXCEPT ![f] = 0] ELSE follows
          /\ follower' = [follower EXCEPT ![l] = 0]
          /\ excuse' = [m \in Msgs |-> excuse[m] \cup (IF m \in dropped THEN why(m) ELSE {})]
          /\ UNCHANGED <<partial, wire, hold, pv>>
\* With Redial, the last end to forget a link leaves nothing of it, so that states differ only in what can still matter.
Last(p, l) == Redial /\ l \notin conns[Other(p)]
Drop(p, l, S) == IF Last(p, l) THEN S \ {l} ELSE S
Tidy(p, l, hb, bta) ==  \* hb and bta: heardBye and byeToA as the step leaves them otherwise
  /\ res' = [q \in Peers |-> Drop(p, l, res[q])] /\ saidBye' = [q \in Peers |-> Drop(p, l, saidBye[q])]
  /\ heardBye' = [q \in Peers |-> Drop(p, l, hb[q])] /\ byeToA' = Drop(p, l, bta)
  /\ kept' = [q \in Peers |-> Drop(p, l, kept[q])]
ovr == <<opened, fails, mgen, lgen, refusing, next, suspect, mfgt, shared, rs>>  \* ov, less what Tidy sets
Disconnect(p, l, cause) ==
  /\ alive' = alive \ {l}
  /\ cutBy' = [cutBy EXCEPT ![l] = IF Last(p, l) THEN "none" ELSE IF l \in alive THEN cause ELSE @]
  /\ Remove(p, l, IF l \in alive THEN cause ELSE cutBy[l])

\* ---- the links
\* With Redial a link that both ends have forgotten may open again: a redial that draws the same nonce.
HeldLinks == {held[i][1] : i \in DOMAIN held} \cup {tail[i][1] : i \in DOMAIN tail}
Free(l) == l \notin alive /\ l \notin conns["a"] \cup conns["b"] \cup HeldLinks
\* The counts would grow for ever. Only their differences are ever compared, and only for links somebody still has.
\* So a redial takes the lowest count still in use off all of them. Rel: the links on which p's counts are still read.
\* A link left unresolved for ever would still pin the lowest, so a count more than Spread behind counts as Spread behind.
Spread == 2
Most(a, b) == IF a > b THEN a ELSE b
Off(n, base) == IF n > base THEN n - base ELSE 0
Rel(p, l) == (IF Dedup \in {"count", "links"} \/ Hold = "genWire" THEN conns["a"] \cup conns["b"] \cup HeldLinks ELSE conns[p]) \ {l}
Least(S) == CHOOSE n \in S : \A k \in S : n <= k
Base(p, l) == Most(Off(gen[p], Spread), Least({gen[p]} \cup {mgen[p][x] : x \in Rel(p, l)}
                                                \cup {lgen[p][x] : x \in Rel(p, l) \cap res[p] \cap conns[p]}))
BaseF(p, l) == Most(Off(fgt[p], Spread), Least({fgt[p]} \cup {mfgt[p][x] : x \in Rel(p, l)}))
RelS(l) == (conns["a"] \cup conns["b"] \cup HeldLinks) \ {l}
BaseS(s, p, l) == Most(Off(s[p], Spread), Least({s[p]} \cup {said[p][x] : x \in RelS(l) \cap (IF Tell = "late" THEN conns[p] \cup wr[p] ELSE wr[p])}))
\* Prompt: a count that can be written is written before a dial, a refusal, a resolve or a noticed death. Without
\* it a pair redials for ever only because each count is written just after its link was refused.
WriteDue == Tell \in {"dialFirst", "second", "late"} /\ \E p \in Peers : \E x \in conns[p] \ wr[p] : Tell = "dialFirst" => x \in hw[Other(p)]
Says(n) == IF ~Echo THEN {0} ELSE IF Lie THEN {0, n, Spread + 1} ELSE {n}  \* what a's hello may say it has read
\* Link l opens, dialled by one of D. s: each end's count as it reads it for its Open.
Opens(l, D, s) ==
  /\ l \notin opened \/ (Redial /\ Free(l))
  /\ Prompt => ~\E p \in Peers : \E x \in conns[p] : x \notin alive /\ cutBy[x] \notin {"none", "linkDied"}
  /\ Prompt => ~WriteDue
  /\ opened' = opened \cup {l} /\ alive' = alive \cup {l} /\ cutBy' = [cutBy EXCEPT ![l] = "none"]
  /\ conns' = [p \in Peers |-> conns[p] \cup {l}]
  /\ IF ~Redial
     THEN /\ mgen' = [p \in Peers |-> [mgen[p] EXCEPT ![l] = gen[p]]]
          /\ mfgt' = [p \in Peers |-> [mfgt[p] EXCEPT ![l] = fgt[p]]] /\ UNCHANGED <<gen, lgen, fgt, hi>>
          /\ \E e \in Says(hi) : mecho' = [mecho EXCEPT ![l] = e]
          /\ said' = IF Tell = "late" THEN [p \in Peers |-> [said[p] EXCEPT ![l] = s[p]]] ELSE said
          /\ sc' = s /\ UNCHANGED <<wr, hw>>
          /\ dial' = IF Dedup = "trust" THEN [dial EXCEPT ![l] = IF \A p \in D : win[p] # 0 THEN CHOOSE p \in D : TRUE ELSE "none"] ELSE dial
     ELSE /\ gen' = [p \in Peers |-> gen[p] - Base(p, l)] /\ fgt' = [p \in Peers |-> fgt[p] - BaseF(p, l)]
          /\ mgen' = [p \in Peers |-> [x \in Links |-> IF x = l THEN gen[p] - Base(p, l)
                                                      ELSE IF x \in Rel(p, l) THEN Off(mgen[p][x], Base(p, l)) ELSE 0]]
          /\ mfgt' = [p \in Peers |-> [x \in Links |-> IF x = l THEN fgt[p] - BaseF(p, l)
                                                      ELSE IF x \in Rel(p, l) THEN Off(mfgt[p][x], BaseF(p, l)) ELSE 0]]
          /\ lgen' = [p \in Peers |-> [x \in Links |-> IF x \in Rel(p, l) \cap res[p] \cap conns[p]
                                                      THEN Off(lgen[p][x], Base(p, l)) ELSE 0]]
          /\ IF Tell = "open"
             THEN /\ hi' = Off(hi, Base("b", l))
                  /\ \E e \in Says(Off(hi, Base("b", l))) :
                       mecho' = [x \in Links |-> IF x = l THEN e
                                                 ELSE IF x \in Rel("b", l) THEN Off(mecho[x], Base("b", l)) ELSE 0]
                  /\ UNCHANGED <<sc, said, dial, wr, hw>>
             ELSE \E d \in D :
                  \E v \in (IF Guess /\ Tell \in {"blind", "dialFirst"} THEN 0..(Spread + 1) ELSE {0 - 1}) :
                  LET scn == [p \in Peers |-> s[p] - BaseS(s, p, l)]
                      AtOpen(p) == Tell = "seam" \/ (Tell \in {"blind", "dialFirst"} /\ p = d)
                      val(p) == IF p = d /\ v >= 0 THEN v ELSE scn[p]
                      hin == Off(hi, BaseS(s, "b", l))
                  IN /\ sc' = scn /\ hi' = hin
                     /\ dial' = [dial EXCEPT ![l] = IF Tell \in {"blind", "dialFirst"} THEN d ELSE "a"]
                     /\ said' = [p \in Peers |-> [x \in Links |-> IF x = l THEN (IF AtOpen(p) \/ Tell = "late" THEN val(p) ELSE 0)
                                    ELSE IF x \in RelS(l) \cap (IF Tell = "late" THEN conns[p] \cup wr[p] ELSE wr[p]) THEN Off(said[p][x], BaseS(s, p, l)) ELSE 0]]
                     /\ wr' = [p \in Peers |-> (wr[p] \cap RelS(l)) \cup (IF AtOpen(p) THEN {l} ELSE {})]
                     /\ hw' = [p \in Peers |-> (hw[p] \cap RelS(l)) \cup (IF AtOpen(p) THEN {l} ELSE {})]
                     /\ mecho' = [x \in Links |-> IF x = l
                                    THEN (IF Echo /\ Tell \in {"blind", "dialFirst"} /\ d = "a" /\ hin > scn["b"] THEN hin ELSE 0)
                                    ELSE IF x \in RelS(l) THEN Off(mecho[x], BaseS(s, "b", l)) ELSE 0]
  \* the rest only matters for a link that opens again: nothing is left of its earlier life
  /\ res' = [p \in Peers |-> res[p] \ {l}]
  /\ saidBye' = [p \in Peers |-> saidBye[p] \ {l}] /\ heardBye' = [p \in Peers |-> heardBye[p] \ {l}]
  /\ shared' = shared \ {l} /\ lrun' = [lrun EXCEPT ![l] = runb] /\ UNCHANGED <<runb, rounds>>
  /\ kept' = [p \in Peers |-> kept[p] \ {l}] /\ suspect' = [p \in Peers |-> IF suspect[p] = l THEN 0 ELSE suspect[p]]
  /\ byeToA' = byeToA \ {l} /\ wire' = [wire EXCEPT ![l] = <<>>]
  /\ queue' = [queue EXCEPT ![l] = <<>>] /\ started' = [started EXCEPT ![l] = 0] /\ out' = [out EXCEPT ![l] = 0]
  /\ follows' = [x \in Links |-> IF x = l \/ follows[x] = l THEN 0 ELSE follows[x]]
  /\ follower' = [x \in Links |-> IF x = l \/ follower[x] = l THEN 0 ELSE follower[x]]
  /\ ended' = ended \ {l} /\ partial' = [partial EXCEPT ![l] = 0] /\ seen' = [seen EXCEPT ![l] = 0]
  /\ UNCHANGED <<win, drn, refusing, next, awaiting, held, got, excuse, pq, hl, tail, behind>> /\ after' = after \ {l}
Diallers == {p \in Peers : win[p] = 0 /\ ~refusing[p]}
Open(l) == Diallers # {} /\ Opens(l, Diallers, sc) /\ UNCHANGED fails  \* NwLoom dials while the peer is not settled
\* p dials although it has the peer on a live link. Nothing told it that the link is dead: a phone that wakes, say.
\* The hundreds in fails: which ends have been wrong about a healthy link.
Wrong(p) == IF p = "a" THEN 100 ELSE 200
HasBeenWrong(p) == (fails \div 100) \in {Wrong(p) \div 100, 3}
Redoubt(p, l) ==
  /\ Doubt # "never" /\ win[p] # 0 /\ ~refusing[p]
  /\ win[p] \in alive => Doubt = "always" \/ (Doubt = "once" /\ ~HasBeenWrong(p))
  /\ fails' = IF win[p] \in alive /\ Doubt = "once" THEN fails + Wrong(p) ELSE fails
  /\ Opens(l, {p}, IF DoubtCounts THEN [sc EXCEPT ![p] = @ + 1] ELSE sc)
\* b starts again as a new process. It knows nothing, its links are dead, and a is told nothing. The counts in the
\* model are relative, so "b counts from zero" is: b's old hellos say k more than they did, for any k.
Restart ==
  /\ Restarts /\ runb = 0 /\ win["b"] # 0 /\ runb' = 1
  /\ \E k \in 0..Spread :
       /\ mgen' = [mgen EXCEPT !["b"] = [x \in Links |-> IF x \in conns["a"] THEN mgen["b"][x] + k ELSE 0]]
       /\ hi' = IF Echo THEN hi + k ELSE hi
       /\ said' = [said EXCEPT !["b"] = [x \in Links |-> IF x \in conns["a"] \cap wr["b"] THEN said["b"][x] + k ELSE 0]]
  /\ alive' = alive \ conns["b"]
  /\ cutBy' = [x \in Links |-> IF x \in conns["b"] \cap alive THEN "linkDied" ELSE cutBy[x]]
  /\ conns' = [conns EXCEPT !["b"] = {}] /\ win' = [win EXCEPT !["b"] = 0] /\ drn' = [drn EXCEPT !["b"] = {}]
  /\ gen' = [gen EXCEPT !["b"] = 0] /\ lgen' = [lgen EXCEPT !["b"] = [x \in Links |-> 0]]
  /\ refusing' = [refusing EXCEPT !["b"] = FALSE] /\ res' = [res EXCEPT !["b"] = {}]
  /\ saidBye' = [saidBye EXCEPT !["b"] = {}] /\ heardBye' = [heardBye EXCEPT !["b"] = {}]
  /\ kept' = [kept EXCEPT !["b"] = {}] /\ suspect' = [suspect EXCEPT !["b"] = 0]
  /\ awaiting' = {} /\ held' = <<>> /\ partial' = [x \in Links |-> 0] /\ seen' = [x \in Links |-> 0]
  /\ wire' = [x \in Links |-> IF x \in conns["b"] THEN <<>> ELSE wire[x]]
  /\ excuse' = [m \in Msgs |-> excuse[m] \cup
                  (IF \/ \E x \in conns["b"] : \E i \in DOMAIN wire[x] : wire[x][i] = <<m, 2>>
                      \/ \E i \in DOMAIN held : held[i][2] = m
                      \/ \E i \in DOMAIN tail : tail[i][2] = m THEN {"restart"} ELSE {})]
  /\ sc' = [sc EXCEPT !["b"] = 0] /\ wr' = [wr EXCEPT !["b"] = @ \cap conns["a"]] /\ hw' = [hw EXCEPT !["b"] = @ \cap conns["a"]]
  /\ mecho' = IF Tell = "open" THEN mecho ELSE [x \in Links |-> 0]
  /\ tail' = <<>> /\ behind' = {}
  /\ UNCHANGED <<pq, hl, after, opened, fails, byeToA, outbox, next, got, fgt, mfgt, shared, lrun, rounds, dial>>
LinkDie(l) ==
  /\ l \in alive /\ fails % 10 < MaxFail
  /\ alive' = alive \ {l} /\ cutBy' = [cutBy EXCEPT ![l] = "linkDied"] /\ fails' = fails + 1
  /\ UNCHANGED <<rv, opened, mgen, res, lgen, refusing, saidBye, heardBye, byeToA, next, nv>>
\* p learns that l is dead: a close event, a Closed state, the path grace, or the stall timer, which also refuses the peer
Notice(p, l, stalled) ==
  /\ l \in conns[p] /\ l \notin alive /\ (stalled => Stalls /\ win[p] = l) /\ (Prompt => ~WriteDue)
  /\ refusing' = [refusing EXCEPT ![p] = @ \/ stalled]
  /\ Remove(p, l, cutBy[l]) /\ Tidy(p, l, heardBye, byeToA)
  /\ cutBy' = IF Last(p, l) THEN [cutBy EXCEPT ![l] = "none"] ELSE cutBy
  /\ UNCHANGED <<alive, opened, fails, mgen, lgen, next, suspect, mfgt, shared, rs>>
\* Silent: which deaths an end is sure to learn of. A link the far end cut says so. One that died by itself says
\* nothing, so only the end that still has something to write on it finds out, from its stall timer.
Hears(p, l) == ~Silent \/ cutBy[l] # "linkDied" \/ (p = "a" /\ (started[l] # 0 \/ queue[l] # <<>> \/ (win["a"] = l /\ pq # <<>>)))
BackOffOver(p) ==
  /\ refusing[p] /\ refusing' = [refusing EXCEPT ![p] = FALSE]
  /\ UNCHANGED <<rv, alive, cutBy, opened, fails, mgen, res, lgen, saidBye, heardBye, byeToA, next, nv>>

\* ---- resolveIdentity
\* Which of the far end's counts p must have read before it can resolve l, and whether one can never come.
Need(p, l) ==
  CASE Tell = "dialFirst" -> IF p = dial[l] THEN {l} ELSE {}
    [] Tell \in {"second", "late"} -> IF Late = "wait" THEN {l} ELSE IF win[p] = 0 THEN {} ELSE IF Late = "first" THEN {l, win[p]} ELSE {l}
    [] OTHER -> {}
Ready(p, l) == (Tell \in {"dialFirst", "second", "late"} => l \in wr[p]) /\ Need(p, l) \subseteq hw[Other(p)]
Stale(p, l) == RefuseStale /\ mgen[p][l] < gen[p] /\ (Dedup = "trust" => Ready(p, l) /\ RankT(l) <= sc[p])
ResolveRefuse(p, l) ==
  /\ l \in conns[p] \ res[p] /\ (refusing[p] \/ Stale(p, l)) /\ (Prompt => ~WriteDue)
  /\ Disconnect(p, l, "refused") /\ Tidy(p, l, heardBye, byeToA)
  /\ UNCHANGED ovr
MoveTo(w, l) ==  \* NwOutbox.moveTo
  LET ahead == IF started[w] # 0 THEN w ELSE follows[w] IN
  /\ queue' = [queue EXCEPT ![l] = queue[w] \o @, ![w] = <<>>]
  /\ follows' = [follows EXCEPT ![w] = 0, ![l] = ahead]
  /\ follower' = IF ahead = 0 \/ (Mutant = "dropChain" /\ ahead # w) THEN follower ELSE [follower EXCEPT ![ahead] = l]
\* The start mark: the lowest number that may still be written on l, as l becomes a's live link.
Mark(l, n) == IF StartMark /\ l \in alive THEN [wire EXCEPT ![l] = Append(@, <<n, 0>>)] ELSE wire
Never(o, y) == y \notin hw[o] /\ (y \in wr[o] \/ y \notin alive \/ y \notin conns[o])
Stuck(p, l) == \E y \in Need(p, l) : Never(Other(p), y)
PromptOk == \A q \in Peers : \A x \in conns[q] \ res[q] : Stuck(q, x)
\* An end writes its count late: the acceptor under "dialFirst", either end under "second" and "late". It arrives if the link lives.
Write(p, l) ==
  /\ Tell \in {"dialFirst", "second", "late"} /\ l \in conns[p] \ wr[p]
  /\ Tell = "dialFirst" => l \in hw[Other(p)]
  /\ wr' = [wr EXCEPT ![p] = @ \cup {l}] /\ said' = IF Tell = "late" THEN said
                                             ELSE IF Dedup = "trust"
                                             THEN [said EXCEPT ![p][l] = 2 * ((IF win[p] # 0 THEN RankT(win[p]) ELSE sc[p]) \div 4)
                                                                         + IF win[p] = 0 \/ dial[l] = p THEN 1 ELSE 0]
                                             ELSE [said EXCEPT ![p][l] = sc[p]]
  \* Only a loss after this makes the link stale: what an end lost before, its Open says.
  /\ mgen' = IF Dedup = "trust" THEN [mgen EXCEPT ![p][l] = gen[p]] ELSE mgen
  /\ hw' = IF l \in alive THEN [hw EXCEPT ![p] = @ \cup {l}] ELSE hw
  /\ LET h == IF ~Echo THEN hi
              ELSE IF p = "a" /\ Tell = "dialFirst" /\ l \in hw["b"] THEN Most(hi, said["b"][l])
              ELSE IF p = "b" /\ l \in alive /\ l \in conns["a"] THEN Most(hi, IF Tell = "late" THEN said["b"][l] ELSE sc["b"]) ELSE hi
     IN /\ hi' = h
        /\ mecho' = IF Echo /\ p = "a" /\ l \in alive /\ h > sc["b"] THEN [mecho EXCEPT ![l] = h] ELSE mecho
  /\ UNCHANGED <<rv, opened, fails, res, lgen, refusing, saidBye, heardBye, byeToA, next, alive, cutBy,
                 kept, suspect, mfgt, shared, runb, lrun, rounds, dial, fgt, sc>>
\* b reads an echo: a count that a has read from it and that it has not reached. So it started again.
ReadEcho(l) ==
  /\ Tell # "open" /\ mecho[l] # 0 /\ l \in conns["b"]
  /\ sc' = IF mecho[l] > sc["b"] THEN [sc EXCEPT !["b"] = mecho[l] + 1] ELSE sc
  /\ mecho' = [mecho EXCEPT ![l] = 0]
  /\ UNCHANGED <<rv, opened, fails, mgen, res, lgen, refusing, saidBye, heardBye, byeToA, next, alive, cutBy,
                 kept, suspect, mfgt, shared, runb, lrun, hi, rounds, said, dial, wr, hw, fgt>>
DropThird(p) ==  \* "seam": some third peer is dropped, and the one count goes up. Once in a run: the 10 in fails
  /\ Tell \in {"seam", "late"} /\ Third /\ fails % 100 < 10
  /\ sc' = [sc EXCEPT ![p] = @ + 1] /\ fails' = fails + 10
  /\ UNCHANGED <<rv, opened, mgen, res, lgen, refusing, saidBye, heardBye, byeToA, next, nr, alive, cutBy, fgt>>
ResolveOk(p, l) ==
  /\ l \in conns[p] \ res[p] /\ ~refusing[p] /\ ~Stale(p, l) /\ Ready(p, l) /\ (Prompt => ~WriteDue)
  /\ EvictCuts => (win[p] # 0 \/ drn[p] = {})
  /\ OneSided \/ gen["a"] = gen["b"]
  /\ res' = [res EXCEPT ![p] = @ \cup {l}]
  \* Echo: a's hello says it has read a count from b that b has never written. So b has started again, and counts on from there.
  /\ gen' = IF Tell = "open" /\ Echo /\ p = "b" /\ mecho[l] > gen["b"] THEN [gen EXCEPT !["b"] = mecho[l] + 1] ELSE gen
  /\ lgen' = [lgen EXCEPT ![p][l] = gen'[p]]
  /\ hi' = IF Echo /\ p = "a" /\ Tell = "open" THEN Most(hi, mgen["b"][l])
           ELSE IF Echo /\ p = "a" /\ l \in hw["b"] THEN Most(hi, said["b"][l]) ELSE hi
  \* "seam": the echo is a frame of its own, sent only to a peer whose hello says less than it has said before
  /\ mecho' = IF Tell = "seam" /\ Echo /\ p = "a" /\ l \in alive /\ said["b"][l] < hi /\ hi > sc["b"]
              THEN [mecho EXCEPT ![l] = hi] ELSE mecho
  /\ rounds' = IF Restarts /\ p = "a" /\ win[p] # 0 /\ l \in alive /\ lrun[l] = 1 /\ lrun[win[p]] = 0
                   /\ ~\E q \in QuietSays(p, win[p]) : Beats(p, l, win[p]) \/ q
                THEN (IF rounds < 2 THEN rounds + 1 ELSE 2) ELSE rounds
  /\ \E q \in QuietSays(p, win[p]) : LET w == win[p] IN
     /\ kept' = IF Dedup = "cutBoth" /\ w # 0 /\ ~(Beats(p, l, w) \/ q) THEN [kept EXCEPT ![p] = @ \cup {l}] ELSE kept
     /\ IF w = 0
        THEN /\ win' = [win EXCEPT ![p] = l] /\ UNCHANGED <<drn, awaiting, queue, follows, follower>>
             /\ wire' = IF p = "a" THEN Mark(l, next) ELSE wire
        ELSE IF Beats(p, l, w) \/ q
        THEN /\ win' = [win EXCEPT ![p] = l] /\ drn' = [drn EXCEPT ![p] = @ \cup {w}]
             /\ awaiting' = IF p = "b" /\ w \notin heardBye["b"] THEN awaiting \cup {w} ELSE awaiting
             /\ IF p = "a" /\ ~Peer THEN MoveTo(w, l) ELSE UNCHANGED <<queue, follows, follower>>
             /\ wire' = IF p = "a" THEN Mark(l, LET ahead == IF started[w] # 0 THEN w ELSE follows[w]
                                                      qq == queue[w] \o queue[l]
                                                  IN IF ahead # 0 THEN started[ahead] ELSE IF qq # <<>> THEN Head(qq) ELSE next)
                         ELSE wire
        ELSE /\ drn' = [drn EXCEPT ![p] = @ \cup {l}]
             /\ awaiting' = IF p = "b" THEN awaiting \cup {l} ELSE awaiting
             /\ UNCHANGED <<win, queue, follows, follower, wire>>
     \* the peer's queue stays where it is, whichever link wins
     /\ pq' = IF Mutant = "linkQueue" /\ p = "a" /\ w # 0 /\ win'[p] = l THEN <<>> ELSE pq
  /\ behind' = IF p = "a" THEN behind
               ELSE LET gone == {b \in behind : b[2] # l} IN
                    IF OpenWaits = "never" THEN behind
                    ELSE IF OpenWaits \in {"data", "timed"} THEN gone
                    \* a kept link takes its place behind what the live one still waits for
                    ELSE IF win'["b"] # l THEN gone \cup {<<l, b[2]>> : b \in {c \in gone : c[1] = win["b"]}}
                    ELSE gone \cup {<<l, x>> : x \in Opening(l)}
  /\ UNCHANGED <<hl, tail, after>>
  /\ UNCHANGED <<alive, cutBy, opened, fails, mgen, conns, refusing, saidBye, heardBye, byeToA,
                 started, out, ended, next, partial, held, got, seen, excuse, suspect, fgt, sc, mfgt, runb, lrun, said, dial, wr, hw>>
  /\ shared' = IF Redial /\ win'["a"] = l /\ win'["b"] = l THEN shared \cup {l} ELSE shared
CutOrphan(p, l) ==
  /\ EvictCuts /\ win[p] = 0 /\ l \in drn[p]
  /\ Disconnect(p, l, "evictCut") /\ Tidy(p, l, heardBye, byeToA) /\ UNCHANGED ovr

\* ---- a's app and a's writers
Offer ==  \* sendTo: onto the queue of the peer's live link
  /\ next <= M /\ win["a"] # 0 /\ next' = next + 1
  /\ IF Peer THEN pq' = Append(pq, next) /\ UNCHANGED <<queue, hl, tail, after, behind>>
     ELSE queue' = [queue EXCEPT ![win["a"]] = Append(@, next)] /\ UNCHANGED pv
  /\ UNCHANGED <<alive, cutBy, opened, fails, mgen, conns, res, lgen, win, drn, gen, refusing, saidBye, heardBye,
                 byeToA, wire, started, out, follows, follower, ended, partial, hold, excuse, nv>>
Writes(l) == l \in conns["a"] /\ l \in res["a"] /\ l \notin ended
wvx == <<alive, cutBy, opened, fails, mgen, conns, res, lgen, win, drn, gen, refusing, heardBye, byeToA, ended,
        next, partial, hold, nv>>
wv == <<wvx, excuse>>
Take(l) ==  \* NwOutbox.next
  /\ ~Peer /\ Writes(l) /\ started[l] = 0 /\ follows[l] = 0 /\ queue[l] # <<>>
  /\ WaitBye => \A w \in (drn["a"] \cap conns["a"]) \ heardBye["a"] : ~Earlier("a", w, l)
  /\ started' = [started EXCEPT ![l] = Head(queue[l])] /\ queue' = [queue EXCEPT ![l] = Tail(@)]
  /\ UNCHANGED <<wv, pv, saidBye, wire, out, follows, follower>>
Piece(l) ==  \* startPiece and handOver. A dead link's transport still takes the bytes, or Notice(stalled) follows.
  /\ Writes(l) /\ started[l] # 0 /\ out[l] < 2
  /\ out' = [out EXCEPT ![l] = @ + 1]
  /\ wire' = IF l \in alive THEN [wire EXCEPT ![l] = Append(@, <<started[l], out[l] + 1>>)] ELSE wire
  /\ excuse' = IF l \notin alive /\ out[l] = 1 THEN [excuse EXCEPT ![started[l]] = @ \cup Adm(cutBy[l])] ELSE excuse
  /\ UNCHANGED <<wvx, pv, saidBye, queue, started, follows, follower>>
Finish(l) ==  \* NwOutbox.finished
  /\ Writes(l) /\ out[l] = 2 /\ hl' = IF hl = l THEN 0 ELSE hl
  /\ started' = [started EXCEPT ![l] = 0] /\ out' = [out EXCEPT ![l] = 0]
  /\ follows' = IF follower[l] # 0 THEN [follows EXCEPT ![follower[l]] = 0] ELSE follows
  /\ follower' = [follower EXCEPT ![l] = 0]
  /\ UNCHANGED <<wv, pq, tail, after, behind, saidBye, queue, wire>>
\* The peer's writer: the next frame, on whichever link is live now. Taking the frame, choosing the link and marking it
\* in use are one step. It has at most one frame in hand, so a new link's frames wait for the one on the old link.
WriterTake ==
  /\ Peer /\ pq # <<>> /\ win["a"] # 0 /\ (hl = 0 \/ (Mutant = "noWait" /\ hl # win["a"]))
  /\ IF Mutant = "splitChoice" THEN hl' = win["a"] /\ UNCHANGED <<pq, started>>
     ELSE hl' = win["a"] /\ started' = [started EXCEPT ![win["a"]] = Head(pq)] /\ pq' = Rest(pq)
  /\ UNCHANGED <<wv, tail, after, behind, saidBye, queue, wire, out, follows, follower>>
WriterBegin ==  \* the rig: the link was chosen in an earlier step
  /\ Mutant = "splitChoice" /\ hl # 0 /\ started[hl] = 0 /\ pq # <<>>
  /\ started' = [started EXCEPT ![hl] = Head(pq)] /\ pq' = Rest(pq)
  /\ UNCHANGED <<wv, hl, tail, after, behind, saidBye, queue, wire, out, follows, follower>>
CapCut(l) ==  \* limitHoldBack: the 30 s are up, or the last piece would begin too late
  /\ Cap /\ ~Peer /\ Writes(l) /\ started[l] # 0 /\ out[l] < 2 /\ follower[l] # 0 /\ follower[l] \notin ended
  /\ Prompt => PromptOk
  /\ Disconnect("a", l, "cap") /\ Tidy("a", l, heardBye, byeToA) /\ UNCHANGED ovr

\* ---- goodbyes
ByeA(l) ==  \* "peer": behind the writer's last frame on l, or at once if the writer is not on l
  /\ Writes(l) /\ l \in drn["a"] \ saidBye["a"] /\ (started[l] = 0 \/ Mutant = "earlyBye") /\ queue[l] = <<>>
  /\ after' = IF ~CloseWaits /\ l \in heardBye["a"] THEN after \cup {l} ELSE after
  /\ saidBye' = [saidBye EXCEPT !["a"] = @ \cup {l}]
  /\ wire' = IF l \in alive THEN [wire EXCEPT ![l] = Append(@, Bye)] ELSE wire
  /\ UNCHANGED <<wv, pq, hl, tail, behind, queue, started, out, follows, follower>>
ByeB(l) ==
  /\ l \in drn["b"] \ saidBye["b"]
  /\ saidBye' = [saidBye EXCEPT !["b"] = @ \cup {l}]
  /\ byeToA' = IF l \in alive THEN byeToA \cup {l} ELSE byeToA
  /\ UNCHANGED <<rv, alive, cutBy, opened, fails, mgen, res, lgen, refusing, heardBye, next, nv>>
ReadByeA(l) ==  \* the end that said goodbye first closes, on reading the other's
  /\ l \in byeToA /\ l \in conns["a"] /\ l \in res["a"]
  /\ IF l \in drn["a"] /\ l \in saidBye["a"] /\ ~Peer
     THEN Disconnect("a", l, "byeClose") /\ Tidy("a", l, [heardBye EXCEPT !["a"] = @ \cup {l}], byeToA \ {l})
     ELSE /\ byeToA' = byeToA \ {l} /\ heardBye' = [heardBye EXCEPT !["a"] = @ \cup {l}]
          /\ UNCHANGED <<rv, alive, cutBy, fgt, sc, res, saidBye, kept>>
  /\ UNCHANGED ovr
\* "peer": both goodbyes are through, and what a wrote is reported. ~CloseWaits is a mesh as it is today: at once.
CloseA(l) ==
  /\ Peer /\ l \in drn["a"] \cap saidBye["a"] \cap heardBye["a"] /\ (CloseWaits => l \in alive /\ ~Unread(l))
  /\ Disconnect("a", l, IF CloseWaits \/ l \in after THEN "quiet" ELSE "byeClose") /\ Tidy("a", l, heardBye, byeToA)
  /\ UNCHANGED ovr

\* ---- b's bytes loop
Reads(l) == l \in conns["b"] /\ l \in res["b"] /\ wire[l] # <<>>
HelloInTime == LateHello \/ (conns["b"] \cap res["a"]) \subseteq res["b"]
ReadData(l) ==
  /\ Reads(l) /\ Head(wire[l]) # Bye
  /\ HelloInTime /\ ~ReadyHeld
  /\ LET m == Head(wire[l])[1]
         k == Head(wire[l])[2]
         last == k = 2 IN
     /\ wire' = [wire EXCEPT ![l] = Tail(@)]
     /\ partial' = [partial EXCEPT ![l] = IF k = 1 THEN m ELSE IF k = 2 THEN 0 ELSE @]
     /\ seen' = [seen EXCEPT ![l] = IF k = 0 THEN (IF m - 1 > @ THEN m - 1 ELSE @) ELSE IF m > @ THEN m ELSE @]
     /\ behind' = IF last THEN AtFrame(l) ELSE behind
     /\ IF ~last THEN UNCHANGED <<held, got, excuse>>
        ELSE IF Num
        THEN /\ UNCHANGED got
             /\ held' = IF m <= Hw \/ m \in HeldNums THEN held ELSE Append(held, <<l, m>>)
             \* below what was delivered, and never delivered itself: its gap was given up
             /\ excuse' = IF m <= Hw /\ ~\E i \in DOMAIN got : got[i] = m THEN [excuse EXCEPT ![m] = @ \cup {"gapLost"}] ELSE excuse
        ELSE IF MustWaitB(l, awaiting, AtFrame(l), held) THEN held' = Append(held, <<l, m>>) /\ UNCHANGED <<got, excuse>>
        ELSE got' = Append(got, m) /\ UNCHANGED <<held, excuse>>
  /\ UNCHANGED <<pq, hl, tail, after, alive, cutBy, ov, conns, win, drn, gen, awaiting, outbox, fgt, sc>>
ReadTail ==  \* what had arrived on a link that b has let go. It waits for older links, as before.
  /\ HelloInTime /\ ~ReadyHeld
  /\ \E i \in DOMAIN tail :
      LET l == tail[i][1]
          m == tail[i][2]
          rest == SubSeq(tail, 1, i - 1) \o SubSeq(tail, i + 1, Len(tail))
          \* TailWaits: the last of it lets the newer links' frames go
          aw == IF TailWaits /\ Mutant # "tailStuck" /\ \A j \in DOMAIN rest : rest[j][1] # l THEN awaiting \ {l} ELSE awaiting
          bh == AtFrame(l)
          all == Append(held, <<l, m>>)
          rdy == SelectSeq(all, LAMBDA f : ~MustWaitB(f[1], aw, bh, all))
          R(k) == SelectSeq(rdy, LAMBDA f : Rank(f[1]) = k)
          out3 == R(0) \o R(1) \o R(2) IN
      /\ \A j \in 1..(i - 1) : tail[j][1] # l
      /\ tail' = rest /\ awaiting' = aw /\ behind' = bh
      /\ held' = SelectSeq(all, LAMBDA f : MustWaitB(f[1], aw, bh, all))
      /\ got' = got \o [k \in DOMAIN out3 |-> out3[k][2]]
      /\ UNCHANGED <<pq, hl, after, alive, cutBy, ov, conns, win, drn, gen, seen, partial, wire, outbox, excuse, fgt, sc>>
Release ==  \* OpenWaits: a link that newer frames waited for is open, or gone
  /\ ReadyHeld /\ held' = Keep(awaiting) /\ got' = got \o Flush(awaiting)
  /\ UNCHANGED <<pv, alive, cutBy, ov, conns, win, drn, gen, awaiting, seen, partial, wire, outbox, excuse, fgt, sc>>
GiveUp ==  \* "timed": the 2 s are up
  /\ OpenWaits = "timed" /\ \E l \in Links : (\E x \in Links : <<l, x>> \in behind) /\ behind' = {b \in behind : b[1] # l \/ b[2] = 0}
  /\ UNCHANGED <<pq, hl, tail, after, alive, cutBy, ov, conns, win, drn, gen, awaiting, held, got, seen, partial, wire, outbox, excuse, fgt, sc>>
Unhold ==  \* numbered: the next number is here, or no link might still bring the gap, or the timer ran out
  /\ Num /\ held # <<>>
  /\ MinHeld = Hw + 1 \/ GapBound \/ ~\E x \in conns["b"] : Might(x, MinHeld)
  /\ got' = Append(got, MinHeld) /\ held' = SelectSeq(held, LAMBDA f : f[2] # MinHeld)
  /\ UNCHANGED <<pv, alive, cutBy, ov, conns, win, drn, gen, awaiting, seen, partial, wire, outbox, excuse, fgt, sc>>
ReadBye(l) ==
  /\ Reads(l) /\ Head(wire[l]) = Bye /\ (Tell = "open" \/ mecho[l] = 0)
  /\ IF l \in drn["b"] /\ l \in saidBye["b"]
     THEN Disconnect("b", l, IF Peer THEN "byeRead" ELSE "byeClose") /\ Tidy("b", l, [heardBye EXCEPT !["b"] = @ \cup {l}], byeToA)
     ELSE /\ wire' = [wire EXCEPT ![l] = Tail(@)] /\ heardBye' = [heardBye EXCEPT !["b"] = @ \cup {l}]
          /\ UNCHANGED <<res, saidBye, byeToA, kept>>
          /\ awaiting' = awaiting \ {l} /\ held' = KeepH(awaiting \ {l}) /\ got' = got \o FlushH(awaiting \ {l})
          /\ UNCHANGED <<pv, alive, cutBy, conns, win, drn, gen, partial, seen, outbox, excuse, fgt, sc>>
  /\ UNCHANGED ovr

\* ---- drainBound (awaitDrainBound). May it run out?
DrainExpire(p, l) ==
  LET busy == IF p = "a" THEN started[l] # 0 \/ l \notin saidBye["a"] ELSE l \notin saidBye["b"]
      hearingFrame == p = "b" /\ partial[l] # 0 /\ l \in alive /\ Writes(l) /\ started[l] # 0
      heartbeats == l \in alive /\ win[Other(p)] = l
      \* cutBoth: p refused l for an older link, and the bound ran out with l still open and no goodbye from the far
      \* end. So the far end has not retired l: it is not on the link p kept. A refused link that died by itself
      \* looks the same. Assumes a hello is read within drainBound.
      o == Other(p)
      odd == Dedup = "cutBoth" /\ l \in kept[p] /\ l \notin heardBye[p] /\ win[p] # 0
               /\ IF l \in alive THEN l \in conns[o] \cap res[o] /\ l \notin drn[o] ELSE cutBy[l] = "linkDied"
  IN
  /\ ~Peer /\ l \in drn[p] /\ ~busy /\ ~hearingFrame /\ (Drain = "anyHeard" => ~heartbeats)
  /\ Prompt /\ Tell # "open" /\ p = "a" => mecho[l] = 0 \/ l \notin conns["b"]
  /\ Prompt => PromptOk
  /\ suspect' = [suspect EXCEPT ![p] = IF odd THEN win[p] ELSE @]
  /\ Disconnect(p, l, "drainBound") /\ Tidy(p, l, heardBye, byeToA)
  /\ UNCHANGED <<opened, fails, mgen, lgen, refusing, next, mfgt, shared, rs>>
\* ---- "peer": when a replaced link is cut. A cut loses what b had not read, a window at most: "window".
\* a, 2 s after all it wrote was reported, for want of b's goodbye. Nothing of a's may be lost by that.
\* The rig "cutAtSwap" is a mesh as it is today: 2 s after the swap, whatever a still has there.
CutQuiet(l) ==
  /\ Peer /\ l \in drn["a"] /\ (Mutant = "cutAtSwap" \/ (started[l] = 0 /\ l \in saidBye["a"] /\ ~Unread(l)))
  /\ Prompt /\ Tell # "open" => mecho[l] = 0 \/ l \notin conns["b"]
  /\ Prompt => PromptOk
  /\ Disconnect("a", l, "quiet") /\ Tidy("a", l, heardBye, byeToA) /\ UNCHANGED ovr
\* a, while it has a frame in hand there or something unreported: 10 s without a report, or 30 s in all.
\* b, at any time: 2 s while a is between two frames, 10 s without a piece inside one, or 30 s in all.
CutLate(p, l) ==
  /\ Peer /\ l \in drn[p] /\ IF p = "a" THEN started[l] # 0 \/ Unread(l) ELSE l \in saidBye["b"]
  /\ Prompt /\ Tell # "open" /\ p = "a" => mecho[l] = 0 \/ l \notin conns["b"]
  /\ Prompt => PromptOk
  /\ Disconnect(p, l, "window") /\ Tidy(p, l, heardBye, byeToA) /\ UNCHANGED ovr
LetGoSuspect(p) ==  \* cutBoth: the link p kept is let go, so that the next dial finds p with no link at all
  /\ suspect[p] # 0 /\ suspect[p] = win[p]
  /\ suspect' = [suspect EXCEPT ![p] = 0]
  /\ Disconnect(p, win[p], "suspect") /\ Tidy(p, win[p], heardBye, byeToA)
  /\ UNCHANGED <<opened, fails, mgen, lgen, refusing, next, mfgt, shared, rs>>

PerLink(l) == Open(l) \/ LinkDie(l) \/ Take(l) \/ Piece(l) \/ Finish(l) \/ CapCut(l) \/ ByeA(l) \/ ByeB(l)
                \/ ReadByeA(l) \/ ReadData(l) \/ ReadBye(l) \/ ReadEcho(l)
                \/ CloseA(l) \/ CutQuiet(l) \/ CutLate("a", l) \/ CutLate("b", l)
PerEnd(p, l) == Write(p, l) \/ ResolveRefuse(p, l) \/ ResolveOk(p, l) \/ CutOrphan(p, l) \/ DrainExpire(p, l)
                  \/ (\E s \in BOOLEAN : Notice(p, l, s)) \/ Redoubt(p, l)
Next == Offer \/ WriterTake \/ WriterBegin \/ ReadTail \/ Release \/ GiveUp \/ Unhold \/ Restart \/ (\E p \in Peers : BackOffOver(p) \/ LetGoSuspect(p) \/ DropThird(p)) \/ (\E l \in Links : PerLink(l) \/ \E p \in Peers : PerEnd(p, l))
\* Fairness: everything but a link's failure happens if it stays possible. So a dead link is noticed, by each end.
\* With Silent, only where Hears says so: an end may hold a dead link for ever.
FairLink(l) == /\ WF_vars(Open(l)) /\ WF_vars(Take(l)) /\ WF_vars(Piece(l)) /\ WF_vars(Finish(l)) /\ WF_vars(CapCut(l))
               /\ WF_vars(ByeA(l)) /\ WF_vars(ByeB(l)) /\ WF_vars(ReadByeA(l)) /\ WF_vars(ReadData(l)) /\ WF_vars(ReadBye(l)) /\ WF_vars(ReadEcho(l))
FairEnd(p, l) == /\ WF_vars(Write(p, l)) /\ WF_vars(ResolveRefuse(p, l)) /\ WF_vars(ResolveOk(p, l)) /\ WF_vars(CutOrphan(p, l))
                 /\ WF_vars(DrainExpire(p, l)) /\ WF_vars(Hears(p, l) /\ Notice(p, l, FALSE))
                 \* A dead link that can never resolve is let go. The code has no timer for it, but there a new
                 \* dial takes a new link, and here there are only two.
                 /\ WF_vars(l \in conns[p] \ res[p] /\ Stuck(p, l) /\ Notice(p, l, FALSE))
\* An end that doubts a dead link dials, time and again if it has to. Nothing makes it doubt a healthy one.
FairDoubt(p, l) == WF_vars(win[p] \notin alive /\ Redoubt(p, l))
Spec == /\ Init /\ [][Next]_vars /\ WF_vars(Offer) /\ WF_vars(Unhold)
        /\ \A x \in Links : FairLink(x)
        /\ \A p \in Peers : WF_vars(BackOffOver(p)) /\ WF_vars(LetGoSuspect(p))
        /\ \A p \in Peers : \A x \in Links : FairEnd(p, x) /\ FairDoubt(p, x)
        /\ Peer => /\ WF_vars(WriterTake) /\ WF_vars(WriterBegin) /\ WF_vars(ReadTail) /\ WF_vars(Release)
                   /\ \A x \in Links : /\ WF_vars(CloseA(x)) /\ WF_vars(CutQuiet(x))
                                       /\ WF_vars(CutLate("a", x)) /\ WF_vars(CutLate("b", x))
        \* Prompt: no end loses the same race for ever. A hello that can be read again and again is read once.
        \* Nor does one timer lose to another for ever: a drain bound that can run out time and again does.
        /\ Prompt => \A p \in Peers : \A x \in Links : SF_vars(ResolveOk(p, x)) /\ SF_vars(DrainExpire(p, x))

\* ---- what is checked
NoReorder == \A i, j \in DOMAIN got : i < j => got[i] <= got[j]
NoDup == \A i, j \in DOMAIN got : i # j => got[i] # got[j]
Got(m) == \E i \in DOMAIN got : got[i] = m
Pending(m) ==  \* still on its way somewhere
  \/ \E l \in Links : (\E i \in DOMAIN queue[l] : queue[l][i] = m) \/ started[l] = m
  \/ \E l \in conns["b"] : \E i \in DOMAIN wire[l] : wire[l][i] = <<m, 2>>
  \/ \E i \in DOMAIN held : held[i][2] = m
  \/ m \in Range(pq) \/ \E i \in DOMAIN tail : tail[i][2] = m
Lost(m) == m < next /\ ~Got(m) /\ ~Pending(m)
NothingLost == \A m \in Msgs : Lost(m) => excuse[m] # {}       \* no loss but those nw-send.md admits
\* "peer": nothing follows a goodbye on a link, and a frame from before a let the peer go is never sent on after it.
ByeLast == \A l \in Links : \A i \in DOMAIN wire[l] : wire[l][i] = Bye => i = Len(wire[l])
NoOldFrames == \A m \in Msgs : "lastLink" \in excuse[m] => m \notin Range(pq) /\ (hl = 0 \/ started[hl] # m)
NeverLostAs == \A m \in Msgs : Lost(m) => Watch \notin excuse[m]  \* one admitted loss; VIOLATED means it is reached
DrainsEnd == <>[](drn["a"] = {} /\ drn["b"] = {})
Agree == <>[]((alive # {}) => (win["a"] = win["b"] /\ win["a"] \in alive))
Accounted == <>[](\A m \in Msgs : m < next => Got(m) \/ excuse[m] # {})  \* nothing waits for ever
\* No frame is held for ever, not even one that is excused.
NothingHeld == <>[](held = <<>> /\ tail = <<>>)
\* In the end each end has the other on the same link, and neither changes it again. A pair that cuts and
\* redials for ever fails this. So does one end left on a link the other has given up.
Rejoin == <>[](win["a"] = win["b"] /\ win["a"] # 0)
\* The same, and that link is alive. Rejoin passes a pair that sits on one dead link for ever, and this does not.
OnLive == <>[](win["a"] = win["b"] /\ win["a"] \in alive)
\* The two ends never choose differently between the same two open links: each retiring the one the other lives on.
NoSplit == ~(/\ win["a"] # 0 /\ win["b"] # 0 /\ win["a"] # win["b"] /\ {win["a"], win["b"]} \subseteq alive
             /\ win["b"] \in drn["a"] /\ win["a"] \in drn["b"])
\* No end is retiring the link the other end lives on, to keep a dead link that both once lived on and the other
\* has let go. NoDeadFirst is the same without "both once lived on": the dead link may be one that only this end
\* ever read a hello on.
DeadKept(p, l) == /\ l \in alive /\ win[Other(p)] = l
                  /\ win[p] # 0 /\ win[p] \notin alive /\ win[p] \notin conns[Other(p)]
NoDeadKept == ~\E p \in Peers : \E l \in drn[p] : DeadKept(p, l) /\ win[p] \in shared
\* After b has started again, a never keeps a link of b's dead run over one of its live run. OneRound: at most once.
NoRound == rounds = 0
OneRound == rounds <= 1
NoDeadFirst == ~\E p \in Peers : \E l \in drn[p] : DeadKept(p, l)
\* Leaves out states, and adds none. b's Open on link 2 goes out when it has had link 1 open already.
\* "later": a has link 3 before its own goes out there, and link 2 before link 1 and before it writes a frame.
Kept == \/ Prune = "none"
        \/ /\ 2 \in wr["b"] => 1 \in res["b"]
           /\ Prune = "later" => /\ 2 \in wr["a"] => 3 \in res["a"]
                                 /\ 1 \in res["a"] \/ next > 1 => 2 \in res["a"]
=========================================================================
