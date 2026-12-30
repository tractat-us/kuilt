# Four changes, carried through the floor's rules

From kuilt 0.8 on, an old phone and a new one share a room. [`session.md`](session.md#the-floor-covers-quilter-and-raft-too) says
which changes the old phone survives. Here four real ones go through those rules on paper, as a later author would have to do it.
Three pass, and one does not in the form that it had. The rules left some questions open. They are at the end, with what was decided.

## 1. A new optional field in a CRDT

*The change:* `HyperLogLog` once got the field `sparseIndex` (#895), to send one register in place of all of them. Say it came after 0.8.

| Step | Answer |
|---|---|
| Which row? | "a new field in a CRDT's encoding": only with a higher `needs`, or a new type |
| What does an old member do? | It refuses each delta that has the field, and takes nothing more from its author. Run on the JVM: an old `HyperLogLog` refuses it by name. |
| What does the dump say? | `fixed`, so `verifyWireFormats` fails, whatever `needs` says. It takes a written exception, which nobody has built yet ([question 1](#where-the-rules-gave-no-clear-answer)). |
| So? | **Not in this form.** The gain is a smaller message, and the price is a member that no longer hears its author. |

What passes instead is a new type beside the old one, which an app picks for a new room or under a new key.

A state without the new field must keep its old bytes. That holds only if the field is left out when it is not used. Whether it is depends on
the *app's* format: with `Cbor { encodeDefaults = true }` an unused new field is written, and an old build refuses it. Both were run.

## 2. A new kind of message

*The change:* a state that is too big for one frame goes in parts (#3144). Today somebody who joins a room with such a state has only the deltas, if they are still there.

| Step | Answer |
|---|---|
| Which row? | "a new kind of `QuiltMessage`": yes, beside every kind that the floor release sends, each sent when it was |
| As a field "part 1 of 3" in a `FullState`? | No. The rest of that message is not true without it. |
| What does an old member do? | It drops the parts, and is where it is today: it gets the deltas if they are still there, and else nothing. |
| What does the dump say? | `QuiltMessage` is `open`, so a new kind passes. Its own fields can only grow after its first release. |
| Does it need a `needs`? | It gets the field, as each kind that carries a state does. It writes 0. |
| So? | **It passes,** for a state over the limit, where no `FullState` can go out in any case. |

For a *smaller* state, parts would come on top of the `FullState` and save nothing. A sender that wants to leave the `FullState` out has to know
that everybody who listens reads parts. So the first release with parts also writes an optional number in its `VectorDigest`. No number
means the floor. That field passes too: the digest is still true without it.

A member that has two of three parts acks nothing. A sender's clean-up waits for it, as it waits for any member that is behind.

## 3. A type comes into the floor

*The change:* `JsonCrdt` got a new format (#4799) just before 0.8. It was outside the floor until that was final.

It was final in time for 0.8, so there was nothing to carry through. Its types got the mark `fixed`, and its merge vectors moved out of the exempt group.

Say it had been final only in 0.8.1. A later type will come in like that:

| Step | Answer |
|---|---|
| Which row? | None. The rows are about a type that the floor release had. |
| What does an old member do? | An 0.8 member knows only the old format. It refuses each state, warns in its log, and sees nothing. |
| And a new member with old data? | An 0.8.1 member refuses the old format by name, from an 0.8 member and from its own disk alike. Nothing converts it, so the app [carries the content over](json-document.md#what-an-app-has-stored). |
| What does the dump say? | Marks may change from `outside` to `fixed`. From 0.8.1 on it is compared with that release, not only with the floor. |
| So? | **It passes, with a condition:** a room that uses it has a floor of its own, 0.8.1. |

The format names itself by a number. A document that does not use a later feature keeps the lower number and its bytes. So the next change to it is made in
the format and not in the rules here ([`json-document.md`](json-document.md)).

A list in such a document is sorted by its positions, and nothing sends the order that they sort in. So a change to that order changes no byte of any
state, and splits two builds all the same. Merge vectors have to read such a list as an app does.

## 4. A new kind of Raft entry

*The change:* each node keeps the number of the last request of each client, so that a retry is not applied twice. Nothing ever removes one. An app can call
`ClientSessionTable.closeSession`, but every node has to do it at the same place in the log, and each app has to make up a move for that. Say Raft gets an entry of its own that ends a client's session.

| Step | Answer |
|---|---|
| Which row? | "a new kind of entry of Raft's own": only with a higher `needs`, once a majority knows it, and better once all voters do |
| As a new field in `LogEntry`? | No. An old node stores the entry without it and sends that on. What is new goes in the `command`, and `needs` is 1. |
| What does an old member do? | It stores the entry, acks it and passes it on whole. Its app gets nothing from there on and reads `needsUpdate`. If it wins an election, it is a [caretaker](session.md#raft-a-leader-that-is-too-old-for-its-own-log). |
| Without `needs`? | It would hand the entry to its app as a move, and go on applying retries that the others skip. |
| What does the dump say? | Nothing changes in it. `LogEntry` stays as it is, and what is in the `command` shows in no dump. So the content gets a golden vector. |
| When may a leader write one? | Once every voter can read it. A leader hears only whether a voter is too old for the log *so far*. So the release that reads the entry also says in its answers how much it knows, in an optional field ([question 12](#where-the-rules-gave-no-clear-answer)). |
| And if a voter is too old all the same? | Say its app was put back to an older build. It can win, and is a caretaker. If it alone cannot reach a voter that can read the log, the others hear it and refuse that voter, so the group waits. The release that writes the entry ends that: a voter that can read the log stands by itself, once it has heard nobody but a caretaker, or nobody at all, for too long. It sends the `RequestVote` of a hand-over, which 0.8 answers (#4943). |
| So? | **It passes, in two steps.** One release reads the entry and says so. The leader writes it once all voters have said so, and with that comes the rule of the row above. |

Learners do not count for that, so a spectator with an old app can be left behind by such an entry. The leader makes no learner a voter that cannot read it. The price is an app
that has to be updated, for an entry that nobody needs in a hurry. `closeSession` in a move of the app's own costs nothing of the kind.

## Where the rules gave no clear answer

The coordinator of #4572 decided these on 2026-12-29, and @keddie has not ruled on them.

| # | Question | Decided |
|---|---|---|
| 1 | A type is `fixed` and may never change, but the table allows a change with a higher `needs`. The dump cannot say so. | The table stays, and such a change is allowed. Another mark would not let it through, as the gate goes by the marks of the release. So the gate gets a written exception that names the type, the release and the `needs`. It is built with the first change that needs it. |
| 2 | Who sets `needs`? `Quilter` always writes 0. A type deep inside a state, or inside a type of the app's, has no way to ask for more. | #4815. A type of the app's that forgot to pass the number on would fail without a word. So the encoder collects the highest number, or it is done in another way in which forgetting is impossible. |
| 3 | How does a format number of a type's own, as `JsonCrdt` has, become a `needs`? | The type maps it, by the way of 2. `JsonCrdt` is the first to do so. |
| 4 | An unused new field is written if the app's format writes defaults. | Every new optional field in a state gets `@EncodeDefault(NEVER)`, and a vector of a state that does not use it. This is a rule in [`session.md`](session.md#the-floor-covers-quilter-and-raft-too) now. |
| 5 | "An older build refuses a newer stored format by name." A CRDT's stored state has no number, so it fails with an unknown field or a missing one. | `session.md` says so. Only the log and documents have a number. |
| 6 | Does `ProtocolVersion.CURRENT` go up for a change that fits the tables? | Yes. Else 7 would show a host two equal numbers. The minimum stays. |
| 7 | A room that uses a later type has a floor of its own, and no app can refuse by it. `AdmissionRequest` shows the host no versions, and a joiner's app does not see the host's. | Show both, after 0.8 (#4816). They are on the wire already. |
| 8 | A later `JsonCrdt` in front of an 0.8 member cannot be read, but adds nobody to `peersAhead`, since its `needs` is 0. | #4815 comes before a new format of a document. |
| 9 | The rule for a new kind says "each sent when it was". May a sender drop the old kind once all who listen know the new one? | Yes, if every member present has said so in a field. One that joins counts as one that has not, and what a member has said counts only until its link ends: it may come back with an older app. The row in `session.md` says it now. |
| 10 | A rule without bytes, such as an order or a choice of a clean-up: which are there? | Only the merge vectors show one. A type gets a case for each tie that it breaks. |
| 11 | How does a newer build tell an entry of Raft's own from a move, if `LogEntry` can get no field for it? | By `needs`. If it is above 0, the `command` begins with a number for the kind of entry. A move has 0, so no move of an app can be taken for one. A move of an app may need such an entry too one day. It then gets a kind of its own. |
| 12 | How does a leader know that every voter can read the entry? The answers say only "too old for the log so far". | An optional number in `AppendEntriesResponse`, the highest `needs` that the voter knows. It comes with the first such entry and not in 0.8. Absent it is 0, which is what 0.8 knows, so nothing has to go into the floor for it. The leader also asks a learner for it before it makes that one a voter, since a voter that comes in later could be too old otherwise. |

Questions 2, 3 and 8 are one thing to build: after 0.8, and before the first state with a higher `needs`. An 0.8 member obeys the number already, so it can wait that long.
