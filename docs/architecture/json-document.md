# A shared document: when something is removed and written again

Some friends plan a dinner in one shared document. Ann deletes the poll and starts it again, with her own vote in it. At the
same moment Bob votes in the old poll. Later their phones meet, and Ann's vote is gone. Nobody removed it, and nothing says
that it is missing (#3126).

This page is about the document that replaces today's `JsonCrdt`, and about which other maps have the same fault.

> **Status.** Proposed. A prototype and a search prove it, in the tests of `:kuilt-crdt` under `recreate`. Nothing is built.

## The problem

**Each change has a name, and names are used twice.** A name, or *dot*, is a device and a number: `(Ann, 1)`. A device that has seen a name
knows the change. Today each value in a document counts its own changes. Delete the value, and its count goes too. The next
value starts at `(Ann, 1)` again, and Bob's phone, which knows `(Ann, 1)`, takes the new vote for the old one.

The three cases of #3126 are tests now, `RecreatedKeyProbesTest`: a value, a field and an element of a list. All three still fail on `main`.

**There is a second fault, and it happens more often.** Removed things come back. Bob changes one field while Ann removes the object. That should
bring back Bob's field. Today it can bring back fields that he never touched, since each write carries along all that
its author had written there before (#3119).

## The plain rule

A person who knows nothing of dots expects this:

> **A value is there if it reached you, unless a change by somebody who had seen it also reached you, and that change replaced or
> removed it.**

Two values that did not know of each other both stay. For a list: *if you put an element between two others, everybody sees it between them.*

## Decision

**One history for the whole document, never reset.** All names come from it, at every depth. What is stored at a key is only the changes that still count, and no
history of its own. A remove lists the names that it takes away, and nothing else. This is the map of Almeida, Shoker and Baquero, *Delta State Replicated Data Types*
(arXiv:1603.01529, section 7). `CausalMap` is already that map (#3136). What is missing is a document on top of it, with lists.

**A place in the document holds up to three kinds: values, an object, a list.** Two people can write different kinds at once. All are kept, and
the reader sees the object before the list before the value, as today. But nothing is thrown away: today the losing kind is.
A write takes away all kinds that its author saw there.

**An empty object is something.** Making an object or a list leaves a dot of its own, so `{}` stays when its last field goes.

**A list keeps where an element stands apart from what it holds.** So an element can be changed in place, which today it cannot. Its fields can be written one by one too.
Removing it takes away what it holds, and its place stays, since others may stand after it. If somebody changes it at the same time, it stays, with that change.

**A caller writes values, and never a piece of the document's inside:**

```
doc.set(path, json)            doc.remove(path)
doc.insert(path, after, json)  doc[path]
```

`path` is made of keys and element ids. `JsonNode` goes, and with it the way to build a value with a count of its own. That also ends the false conflicts of
#3119 and #4113, and a nested write sends only itself (#2469).

**`ORMap` keeps only values that can safely start again.** Its other uses have the same fault. That includes counters, which #3126 thought safe: a `GCounter` holds a
number for each device, and one that starts again starts below the old number. Ann's new count is then lost (`todayACountAfterARemoveIsLostInAnORMap`).
`LWWRegister`, whose clock goes on, and `GSet` lose nothing, and are all that `:kuilt-warp` puts in one. A marker interface on the safe types, asked for by `ORMap`, makes the compiler refuse
the rest. A nested map or set goes in a `CausalMap`.

## What was proved

`HistorySearch` plays **every** history of a few actions: write, remove, insert, edit an element, by two or three people, who have heard of any part of
each other's changes. After each action it compares every possible reader with the plain rule.
The rule is worked out from who had seen what, and not from the document.

| Without gaps in what arrives | Histories | Readers | Lost | Came back | Order broken |
|---|---|---|---|---|---|
| **Today**, fields, 2 people, 5 actions | 45,118 | 82,039 | **1,338** | **6,356** | 0 |
| **Today**, a list, 3 people, 4 actions | 11,146 | 22,934 | **72** | **2,068** | 0 |
| **Names never used twice**, fields, 2 people, 5 actions | 45,118 | 82,039 | 0 | **6,820** | 0 |
| **Names never used twice**, a list, 3 people, 4 actions | 11,146 | 22,934 | 0 | **2,068** | 0 |
| **The new document**, fields, 2 people, 5 actions | 45,118 | 82,039 | 0 | 0 | 0 |
| **The new document**, a value, an object and a list at one key, 3 people, 5 actions | 1,342,030 | 3,276,857 | 0 | 0 | 0 |

In all of them the same changes gave the same document in every order.

**With gaps,** when a change comes before one that it builds on, the new document still follows the rule for values: 0 of 3,465,770 readers of a list were wrong.
Its order can break. Somebody who has an element, but not the one before it, sees it at the front, and may put something next to it there. Everybody still ends with the same list.

These are results for short histories, and no proof for long ones. The shorter runs are tests, and run in CI on every target but Apple's, which the nightly runs.
The last row was run once, on 2026-12-28, on the JVM, and so were fields alone and a list alone for 3 people and 5 actions, also with nothing wrong. Two faults put into the prototype on purpose both turned the search red, and so did each half of the clean-up rule when left out.

## What it costs

CBOR bytes, with device names of 36 characters and values of 8. Today's documents are written the way `JsonCrdt` says to. Measured once with a throwaway program, 2026-12-28.

| | Today | New, as the prototype writes it | New, with its own encoding |
|---|---|---|---|
| one value, written by 100 devices | 218,696 | 4,022 | 3,935 |
| an object of 100 fields, one of them rewritten by a second person | 45,439 | 9,356 | 2,669 |
| the message for that one field | 22,889 | 228 | 124 |
| the message that removes the object | 135 | 5,065 | 92 |
| a list of 300 | 92,625 | 81,168 | 12,865 |
| the message for one more element | 92,625 | 440 | 110 |
| the list with all 300 removed | 114,869 | 58,333 | 7,603 |

**What is never freed:** one number for each device that ever wrote, and no more. A key written and removed 300 times leaves 74 bytes. Today the
history of one value grows with the square of its writers (#4106).

**What is freed later:** the places of removed elements, by the clean-up below.

**Time:** a write checks all that is under its top-level key. Adding to a list of 1,000 to 2,000 elements took about 2.5 ms each on a busy laptop. Today's documents
also walk the whole list. The checks can be narrowed to the path when somebody needs it, with no change to bytes.

## What changes on the wire

`JsonCrdt` gets a new encoding, written by hand:

- a **format number** first;
- each device's name **once**, in a table. A dot is then two small numbers;
- the names in the history as **runs**: "Ann 4 to 103" and not a hundred entries. That is what makes a remove small;
- one entry for each list element, with its place and what it holds.

The order is fixed, so equal documents have equal bytes. Reading refuses what no document can hold: a name the history does not have, a name in two places, an empty place.

`ORMap` and `CausalMap` keep their bytes. `Quilter` does not change.

## What an app has stored

**An old document is refused, with an error that names its format.** The app starts again from its current values. Reading it would not be cheap: the names in it
already clash, so each value needs a new name. If two devices each did that, every value would be there twice.

## Future

The PRs, in order. Each has tests first.

| # | PR | Size, without tests |
|---|---|---|
| 1 | The store: values and objects, set and remove by path, over `CausalMap`. Not public yet. | 250 lines |
| 2 | Lists in it: places, order, insert, edit, remove. | 200 lines |
| 3 | The encoding, its checks and golden vectors. | 300 lines |
| 4 | `JsonCrdt` becomes this. `JsonNode` goes. The document tells `Quilter` its history as what it has received. The three tests of #3126 and the search move to the real type. **Breaking.** | 300 new, 600 gone |
| 5 | `ORMap` takes only safe values. The roster example moves off `GCounter`. **Breaking.** | 100 lines |
| 6 | The guide, the skill, the cookbook and the samples. | docs |
| 7 | The clean-up of removed places, beside `RgaGcCoordinator`. | 200 lines |

**1 to 5 have to be in 0.8 for documents to be covered by the floor** ([session.md](session.md)). If they are not, `JsonCrdt` and `ORMap` stay outside it, as ruled.
**7 can come after 0.8.** A clean-up only takes names away, and every build merges that already. But it needs two things from the start, so they are in 2 and 4:

- **Each removal has a dot, kept with the place.** Merging does not need it. It is how a device can tell that everybody knows of the removal.
- **`Quilter` hears the history.** The history says what a device has received, at every depth. That ends #2177 for documents.

A place is forgotten when it holds nothing, every member knows of its removal, all that members say they have is here, and no other place stands after it.
The search tried this too: with 3,496 clean-ups in 126,350 histories, no reader saw a change. If a member is dropped from the room and comes back later with an element that nobody had, that
element goes to the front, for everybody.

This takes the place of `DotRga` in #3137. That design put the removal and the content in one payload, whose merge could fail and stop a replica. Here the list is made of the
stores that `:kuilt-crdt` has, and merging cannot fail. `Rga` stays as it is, for logs.

## Settled — don't reopen

- **Reset and replace.** A remove takes away all that its author saw, and `set` replaces. @keddie ruled on 2026-11-07.
- **No migration.** @keddie ruled on 2026-12-28 that the bytes and the API may break, and that refusing an old format by name is enough.

If this page is accepted, these are settled too:

- **Only make sure that no name is used twice,** with a count that outlives the value, or a number for each life of the value in its dots. It is the smallest fix, and it ends all three cases. But
  removed things still come back, the history still grows with the square of the writers, and every nested write still sends all that its author wrote there. It also needs a second way to write, since the caller
  now makes the names. The floor would then keep all that.
- **Keep the history of a removed value.** It is never freed, and there is one for each key.
- **Fold a removed value's history into the map's.** The two count apart, so `(Ann, 1)` in each is another change. The map would then drop changes that it never saw.
- **Teach `ORMap` to share its history with any value.** A value would need to know where its names come from. That is `CausalMap`.
- **Remove `ORMap`.** `:kuilt-warp` uses it for three boards that are safe.

## Open

For @keddie:

1. **Build this for 0.8,** and hold the release for PRs 1 to 5? The other choice is to ship 0.8 with documents outside the floor. Recommended: build it, and decide on the
   release once 4 is in.
2. **`ORMap`: narrow it, or remove it?** Recommended: narrow it.
3. **An element that one person removes while another changes it stays, with the change.** Fields work like that. Recommended: the same for lists.
4. **A removed element is gone at once,** with no way to read it back. Recommended: yes.

Not decided, and not needed now: moving an element, and a number that several people count up inside a document.

One limit stays. A device that restarts from an old copy, under its old name, uses names twice, as it does everywhere in kuilt. `ReplicaId` says how to avoid that.
