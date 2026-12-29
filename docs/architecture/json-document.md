# A shared document: when something is removed and written again

Some friends plan a dinner in one shared document. Ann deletes the poll and starts it again, with her own vote in it. At the
same moment Bob votes in the old poll. Later their phones meet, and Ann's vote is gone. Nobody removed it, and nothing says
that it is missing (#3126).

This page is about the document that replaces today's `JsonCrdt`, and about which other maps have the same fault.

> **Status.** Accepted by @keddie on 2026-12-28, and being built (#3126). `ORMap` is narrowed. The store under the document is built, with values, objects and lists, and a search
> backs it, in the tests of `:kuilt-crdt` under `recreate`. It has no encoding yet, and `JsonCrdt` does not use it yet.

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

> **What somebody wrote is there if it reached you, unless a change by somebody whom it had reached also reached you, and that change replaced or
> removed it.**

Two values that did not know of each other both stay. For a list: *if you put an element between two others, everybody sees it between them,
and two elements never change places.*

## Decision

**One history for the whole document, never reset.** All names come from it, at every depth. What is stored at a key is only the changes that still count, and no
history of its own. A remove lists the names that it takes away, and nothing else. This is the map of Almeida, Shoker and Baquero, *Delta State Replicated Data Types*
(arXiv:1603.01529, section 7). `CausalMap` is already that map (#3136). What is missing is a document on top of it, with lists.

**A place in the document holds up to three kinds: values, an object, a list.** Two people can write different kinds at once. All are kept, and
the reader sees the object before the list before the value, as today. But nothing is thrown away: today the losing kind is.
A write takes away all kinds that its author saw there. A remove takes away only what it names, and touches nothing beside it.

**An empty object is something.** Every write through an object or a list says again that it is there, with a dot of its own. So `{}` stays when its last field goes,
also if somebody removed the object while that field was written.

**A list is a map whose keys have an order.** The key of an element is its *position*, and nothing else says where it stands. See below.
An element can be changed in place, which today it cannot, and its fields can be written one by one.

**A caller writes values, and never a piece of the document's inside:**

```
doc.set(path, json)            doc.remove(path)
doc.insert(path, after, json)  doc[path]
```

`path` is made of keys and element ids. `JsonNode` goes, and with it the way to build a value with a count of its own. That also ends the false conflicts of
#3119 and #4113, and a nested write sends only itself (#2469).

**Many documents are one document.** #3126 says that a map of documents, `ORMap<String, JsonCrdt>`, is in use. Its keys become the top-level keys of one document,
which then has one history. Nothing else can hold a document inside it.

### `ORMap` keeps only values that can safely start again

- **A counter can lose a count.** A `GCounter` holds a number for each device. Ann counted 3, removes the key, and counts 1. If Bob meanwhile puts back the whole counter
  that he read, Ann's old 3 hides her new 1, and the total is 4. If he puts only what he counted himself, as the roster example did, the total is 2, which is right.
  `ORMap` cannot tell the two apart, so it refuses counters.
- **`LWWRegister` and `LWWMap` are safe if their clock goes on,** on the terms below.
- **`GSet` loses no write.** It stays allowed.
- **What went with the key can come back,** when somebody writes to the old value at the same time: members of a `GSet`, and fields of an `LWWMap`, even one that was
  removed inside it. The guide says this.

`:kuilt-warp` puts only registers and `GSet`s in one. The marker interface `Restartable` sits on the safe types, and `ORMap` asks for it, so the compiler refuses
the rest. `RestartableTest` shows both sides: the three types keep every write, and a `GCounter`, an `ORSet`, an `MVRegister` and a `TwoPhaseSet` lose some.
A nested map or set goes in a `CausalMap`.

**A clock has to go on for real.** A register that is stamped with its own last timestamp plus one starts again with the value, and loses writes like a counter. An
`LWWTimestampSource` does not, on three terms: there is one for the whole map, it is told of every value that is merged (`advancePast`), and the app stores a timestamp
from it with the map. The stored map cannot give that back, since a removed key took its timestamps along. `RestartableTest` leaves out the second and the third, and loses a
write each time.

**`JsonNode` carries the marker too, and is not safe.** Today's document keeps its fields in an `ORMap`, so the compiler asks for it. The exception goes when `JsonCrdt` becomes the new document.
Until then an `ORMap` of `JsonNode`s compiles and can lose writes. One of `JsonCrdt`s no longer compiles.

## Where an element stands

**A position is a name that can be sorted.** Think of house numbers. Between 4 and 5 you can always add 4½, and nobody has to ask what became of number 4.
Two positions can be compared with nothing else at hand, so:

- an element never moves, whatever is removed around it, and whatever has not arrived yet;
- a removed element leaves no entry behind, and there is nothing to clean up later;
- an element that is changed while its list is removed comes back where it was.

It is the way down the tree that a `Fugue` builds, written out in full. Each step has a side, an author, the author's run, and the number of a dot of the element.
A run is what one person adds going on from one spot. The dot makes a position unlike any other, and rests on nothing but that dots are never used twice.

**Three rules choose a new position,** and the sort order goes with them:

- **It hangs beside one of its two neighbours,** right of the one before or left of the one after: its author's own, or else the newer. So what somebody types in one go, forwards, backwards or
  in any order, stays in one piece, though another types at the same spot. To tell which is newer, a position carries its *age*: one more than that of the newer neighbour it was made beside.
- **It hangs as high in the tree as it fits.** If its author has a run there it goes on with that, and else it starts one. So a list that grows at an end stays flat, whoever adds to it.
- **Of several runs at one spot, the newer stands further out.** Without this the second rule finds no room.

If one neighbour is on the way to the other, only the spot beside the lower one is free, and the first rule does not choose.

The age comes last in the order: it counts only between two positions with the same steps, which no device makes unless it used a dot twice. If an age is wrong, no element moves and none is lost: runs may mix, and positions may get longer. The first version of these rules looked at neither age nor height. Two people's runs could mix,
and 300 people who each added one element made a position of 300 steps.

**One's own neighbour goes before a newer one,** for people who hear of each other while they type. Bob types, Ann adds something behind it, and Bob types on. Hung beside Ann's, his next
element would be the start of a new run, and what a third person typed could land inside his. The second version of the rules did that.

**What a removed element does leave is its steps,** inside the positions of elements that were put beside it. They go when those go. They stay few: a list of 100 in which three people made 10,000 moves
has 16 steps on average.

**A position is never replaced.** It is the element's id. So this version has no *move*: remove and insert do it, and a change made at the same time stays at the old place.
A real move can come later as a second, replaceable position beside the first. That is a new format number.

**Three ways to do it were tried:**

| | Elements change places | What a removed element leaves | Bytes of an element's place |
|---|---|---|---|
| Name the element before it (the first version of this page) | **yes**: `[1,2,3]`, changed to `[10,20,30]` while removed, reads `[30,20,10]` for good | its place, until a clean-up | small |
| The same, and a change writes the place again | **yes**, for 1,236 of 499,170 readers | its place, until a clean-up | small |
| **The whole way, in the position** | no | **no entry** | grows with how the list was made |

The second is what the review proposed. An element can stand after one that is gone everywhere, and nothing is left to say where that one stood. Whichever
rule then breaks the tie, some history reads two elements the wrong way round. Sorting the lost ones the other way gave 1,056.

**`Rga` and `Fugue` take the other way out** ([#4767](https://github.com/tractat-us/kuilt/pull/4767)): a removed element keeps its place for ever, and loses only its value. The idea behind both is one:
*where an element stands must not rest on something that can go away.* The answers differ for good reasons:

- **A text has many elements and few people.** Its places pack to a few bytes each. Whole positions would cost more there.
- **A document removes whole branches.** A key that is removed must leave no entry, at any depth, or the document never shrinks. And a kept place helps only somebody who has received it.

They can share the packed form: each author named once, and runs written as one entry. And they share a test already: `RunsStayWhole` runs on both. A document that holds long text should wait for a text type, and not use a list of letters.

## What was proved

`HistorySearch` plays **every** history of a few actions by two or three people, who have heard of any part of
each other's changes. After each action it compares every possible reader with the plain rule: what the document holds, what `read()` shows, and the order of every list.
The rule is worked out from who had seen what, and not from the document. Seven sets of actions cover fields, an object in an object, a list, changes inside a list, three kinds at one key, a list in an object,
and objects and lists in a list.

| 5 actions, by 2 people if it does not say 3 | Histories | Readers | Lost | Came back | Shown wrong | Moved |
|---|---|---|---|---|---|---|
| **Today**, fields | 43,977 | 81,532 | **1,251** | **5,257** | **822** | 0 |
| **Today**, a list | 249,597 | 467,346 | **4,563** | **46,167** | **3,720** | 0 |
| **Names never used twice**, fields | 44,085 | 81,640 | 0 | **5,635** | **822** | 0 |
| **Names never used twice**, a list | 249,867 | 467,616 | 0 | **46,518** | **3,720** | 0 |
| **The new document**, fields | 46,957 | 85,472 | 0 | 0 | 0 | 0 |
| **The new document**, an object in an object | 345,529 | 630,808 | 0 | 0 | 0 | 0 |
| **The new document**, a list | 273,519 | 499,206 | 0 | 0 | 0 | 0 |
| **The new document**, a list in an object | 71,009 | 129,519 | 0 | 0 | 0 | 0 |
| **The new document**, objects and lists in a list | 280,510 | 502,938 | 0 | 0 | 0 | 0 |
| **The new document**, changes inside a list, 3 people | 1,700,890 | 4,022,022 | 0 | 0 | 0 | 0 |
| **The new document**, three kinds at one key, 3 people | 4,661,589 | 11,470,091 | 0 | 0 | 0 | 0 |

Here everybody gets a change after those that it builds on. In all of them the same changes gave the same document in every order. Nobody acts on a document that is already wrong, so the counts for today are of first faults.

**With gaps,** when a change comes before one that it builds on, the new document keeps the same rule, the order too: all seven sets, 3 people and 4 actions, 2,968,414 readers, none wrong.

**Longer histories are drawn at random:** 20 actions by 4 people, up to five steps deep, 3,000 of them with gaps and 3,000 without. None was wrong.

**What somebody types stays in one piece.** `RunsStayWhole` lets three people change a list, and then type four elements each at one time. In 180,000 such runs where all had seen the same, 180,000 where each had seen
another part, and 180,000 with gaps too, none had anything in it that its author had not seen. A `Fugue` passes the same test.

**People who hear of each other as they type can still get mixed, but rarely.** Three people typed four elements each, and before each element heard of another every second time.
In 120,000 such lists, 1.1 % had a run with something else in it. With the newer neighbour first it was 2.6 % for typing forwards, 4.6 % backwards, and 6.0 % for each their own way. In a `Fugue`
it is 4 to 10 %, of 18,000 lists.

**Faults were put into the code on purpose, and each turned a test red:** ten in the store, and fifteen more in the lists. Of the fifteen the search finds seven. It cannot see that runs mix or that
positions grow, and the tests for those find the others. Among the faults are a remove that is passed up as a write, which was a real one of the first version: removing an element of the list `p/l`
took away a value that somebody else had just written to `p`.

### What the search does not see

- **Histories longer than these.** This is no proof for all of them.
- **Elements that hold no value.** Two empty objects in one list look alike to it, so it does not check their order. It knows an element by the values in it.
- **Lists written whole with more than one element.** A single test covers one.
- **Runs that mix, and positions that grow.** They break no rule of its own, and have tests of their own.
- **The real encoding, and a real `Quilter`.** PRs 3 and 4 bring those tests.
- **A device that restarts from an old copy** under its old name. It uses names twice, as everywhere in kuilt, and then two
  readers can differ for good: one sees the old value under that name, and the other the new one. `ReplicaId` says how to avoid that.

The short runs are tests, and run in CI on every target but Apple's, which the nightly runs. The JVM has longer ones. The table was made once, on 2026-12-28, on the JVM, and the rows of the new document are of the
code that is built.

## What it costs

CBOR bytes, with device names of 36 characters and values of 8. Today's documents are written the way `JsonCrdt` says to. Measured once with a throwaway program, 2026-12-28.

| | Today | New, as the prototype writes it | New, with its own encoding |
|---|---|---|---|
| one value, written by 100 devices | 218,696 | 4,022 | 3,935 |
| an object of 100 fields, one of them rewritten by a second person | 45,439 | 9,366 | 2,679 |
| the message for that one field | 22,889 | 345 | 131 |
| the message that removes the object | 135 | 5,393 | 97 |
| a list of 300, added at the end | 92,625 | 50,594 | 10,908 |
| the message for one more element | 92,625 | 446 | 109 |
| the list with all 300 removed | 114,869 | 141 | 61 |

**What is never freed:** one number for each device that ever wrote, about 39 bytes each with these names. A key that one device wrote and removed 300 times leaves 74 bytes, and
a whole document that it removed leaves no more. Today the history of one value grows with the square of its writers (#4106).

**What a position costs** depends on how the list was made. The bytes are with the own encoding:

| How the list was made | Steps, average / most | Last message | Whole list |
|---|---|---|---|
| 300 at the end, by one person | 1 / 1 | 109 | 10,908 |
| 300 at the end, by two in turn | 1 / 1 | 156 | 10,991 |
| 300 at the front, by two in turn | 2 / 2 | 159 | 10,991 |
| **a sign-up list: 300 people add one each at the end** | 1 / 1 | 142 | 22,752 |
| the same, above a last line that stays last | 3 / 3 | 226 | 22,752 |
| the same, under a first line that stays first | 2 / 2 | 184 | 22,752 |
| 300 anywhere, by two people | 4.8 / 11 | 166 | 10,347 |
| a to-do list of 100, after 10,000 moves by three people | 16 / 34 | 187 | 4,846 |
| **300, always in the exact middle, by one person** | 150 / 300 | **1,788** | 11,550 |

**The exact middle is the worst case, and stays so.** Every element goes between the last two, so each hangs from the one before. A message grows by about 6 bytes for each
element, and the memory grows with the square: 45,000 steps for 300 elements. The whole list still packs small, as neighbours share their way. It is an unlikely list to make by hand. A program that would should write
the whole list at once. In a list inside a list, a message carries the position of each element on its way too.

**Time:** a write checks all that is under its top-level key. The 2,000th element at the end took about 4 ms on a busy laptop, and the 1,000th in the exact middle about 150 ms. Today's documents
also walk the whole list. The checks can be narrowed to the path when somebody needs it, with no change to bytes. Reading takes time in proportion to what is there: 2 µs for 40 lists inside each other.

## What changes on the wire

`JsonCrdt` gets a new encoding, written by hand:

- a **format number** first;
- each device's name **once**, in a table. A dot is then two small numbers;
- the names in the history as **runs, with a step**: "Ann, every second one from 4 to 102". That is what makes a remove small, as each write makes more than one dot;
- the elements of a list in order, each with its age and only the part of its position that differs from the one before.

The order is fixed, so equal documents have equal bytes. Reading refuses what no document can hold: a name the history does not have, a name in two places, an empty place, a position with no steps.

**A document is at most 100 steps deep, and that is a rule of the format.** Whoever writes is refused a deeper one, and so is whoever reads one that somebody sent. Without a limit, a device with much stack
could send a document that a device with little cannot merge, and it would fail again each time that it arrives. On the JVM with 512 KB of stack a write works to a depth of about 970 (measured in the review of the store), so 100
leaves room. Merging makes nothing deeper. PR 3 brings the check, and measures the other targets first: if one of them needs a lower number, that number is the rule for all.

`ORMap` and `CausalMap` keep their bytes. `Quilter` does not change.

## What an app has stored

**An old document is refused, with an error that names its format.** The new build cannot read it, not even to convert it: names in it already clash, and two devices that
converted their own copies would give one name to two values. To keep the content:

1. With the **old** build, write the document out as plain JSON.
2. With the new build, **one** device writes that JSON into a new document.
3. All others join with an empty one. If a second device writes it in too, every list element is there twice.

## Future

The PRs, in order. Each has tests first.

| # | PR | Size, without tests |
|---|---|---|
| 1 | The store: values and objects, set and remove by path, over `CausalMap`. Not public yet. | 250 lines |
| 2 | Lists in it: positions and how they are chosen, insert, change, remove. `RunsStayWhole` moves to it, and stays shared with `Fugue`. | 150 lines |
| 3 | The encoding, its checks and golden vectors. The limit on depth, in writing and in reading. | 300 lines |
| 4 | `JsonCrdt` becomes this. `JsonNode` goes. The tests of #3126 move to the real type. A test over a real `Quilter` with late joiners. `demo/workspace-state` moves. **Breaking.** | 300 new, 600 gone |
| 5 | `ORMap` takes only safe values. The roster example moves off `GCounter`. **Breaking.** Goes first. `JsonNode` stays an exception until 4. | 100 lines |
| 6 | The guide, the skill, the cookbook and the samples. | docs |

**0.8 does not wait for this.** `ORMap` is fixed and is in its floor. `JsonCrdt` stays outside until 4 has landed ([session.md](session.md)), as @keddie ruled.

The document needs no clean-up of removed elements, as it keeps none. So #2177 ends for documents, and so does the need for `DotRga` in #3137.
That design put the removal and the content in one payload, whose merge could fail and stop a replica. Here the list is made of the
stores that `:kuilt-crdt` has, and merging does not throw. As in every type here, it gives all the same document only if no name is used twice. `Rga` stays as it is, for logs.

## Settled — don't reopen

- **Reset and replace.** A remove takes away all that its author saw, and `set` replaces. @keddie ruled on 2026-11-07.
- **No migration.** @keddie ruled on 2026-12-28 that the bytes and the API may break, and that refusing an old format by name is enough.
- **0.8 does not wait.** @keddie ruled on 2026-12-28 that documents stay outside the floor until they are fixed.
- **`ORMap` is narrowed, not removed,** with the note on `GSet`. @keddie, 2026-12-28.
- **An element that one person removes while another changes it stays, with only what was changed.** Bob changes the price of a venue that Ann removes: the venue comes back with a price and
  no name. Fields work like that too, and the guide will warn of it. An app that wants all or nothing writes the whole element. @keddie, 2026-12-28.
- **A removed element is gone at once,** with no way to read it back. @keddie, 2026-12-28.

Turned down, with the page:

- **Only make sure that no name is used twice,** with a count that outlives the value, or a number for each life of the value in its dots. It is the smallest fix, and it ends all three cases. But
  removed things still come back, the history still grows with the square of the writers, and every nested write still sends all that its author wrote there. It also needs a second way to write, since the caller
  now makes the names.
- **Keep the history of a removed value.** It is never freed, and there is one for each key.
- **Fold a removed value's history into the map's.** The two count apart, so `(Ann, 1)` in each is another change. The map would then drop changes that it never saw.
- **Teach `ORMap` to share its history with any value.** A value would need to know where its names come from. That is `CausalMap`.
- **Remove `ORMap`.** `:kuilt-warp` uses it for three boards that are safe.
- **Keep the place of a removed element, in a document.** See [the comparison](#where-an-element-stands).

## Open

Not decided, and not needed now: a number that several people count up inside a document.
