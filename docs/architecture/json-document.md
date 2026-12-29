# A shared document: when something is removed and written again

Some friends plan a dinner in one shared document. Ann deletes the poll and starts it again, with her own vote in it. At the
same moment Bob votes in the old poll. Later their phones meet, and Ann's vote is gone. Nobody removed it, and nothing says
that it is missing (#3126).

This page is about the document that `JsonCrdt` is now, and about which other maps had the same fault. **"Today" on this page is the `JsonCrdt` before it.**

> **Status.** Accepted by @keddie on 2026-12-28, and built (#3126). `ORMap` is narrowed, and `JsonCrdt` is this document. A search backs it, in the tests of `:kuilt-crdt` under
> `recreate`. [The guide](../../Writerside/topics/crdt-jsoncrdt.md) says how to use it.

## The problem

**Each change has a name, and names are used twice.** A name, or *dot*, is a device and a number: `(Ann, 1)`. A device that has seen a name
knows the change. Today each value in a document counts its own changes. Delete the value, and its count goes too. The next
value starts at `(Ann, 1)` again, and Bob's phone, which knows `(Ann, 1)`, takes the new vote for the old one.

The three cases of #3126 are tests, `RecreatedKeyProbesTest`: a value, a field and an element of a list. They run on `JsonCrdt`, and on a small document that has the fault on purpose and has to show it.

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
doc.edit(replica) {                doc[path]   doc.elements(path)   doc.content
    set(path, content)
    val id = insert(path, after, content)
    remove(path)
}
```

**All writes go through `edit`, and it returns one change for the whole block.** Two writes by one device on the same document would get the same name, so
each would delete what the other wrote, and no error would say so. In a block each write is made on what the last one left. Two blocks on the
same document still have that fault, so `Quilter.mutate` hands each block the newest document, and refuses a second `mutate` inside the first (#4819). `JsonEditorTest` shows both.

`path` is made of keys and element ids, and `after` is an element id, or `null` for the front. `JsonNode` goes, and with it the way to build a value with a count of its own. That also ends the false conflicts of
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

### When a tap comes too late

An app holds the id of an element from what it last showed. Somebody else's remove arrives, and then the user taps.

- **`insert` after an element that is gone works.** The id holds the position, so the place is known. If the whole list is gone, it is made again. But if a plain value or an
  object stands in its place, the `insert` is refused like a `set`: who names an element saw a list, and does not mean to take away what came after it.
- **`set` below it, or of it, is refused with `ElementGoneException`,** which has a name of its own so that an app can tell it from a fault. Making the element again would
  bring back something that the user did not see go, with one field in it.
- **`remove` does nothing,** as the user has what they wanted.

**What was read can be written elsewhere as it is,** a conflict too: a value with two candidates is written with two, and stays open between them.

**An element id has no text or byte form,** on purpose. An app that wants to send "Ann is editing this item" will ask for one. It would be a format of its own, to be kept like that
of the document, so it waits until somebody asks.

## Where an element stands

**A position is a name that can be sorted.** Think of house numbers. Between 4 and 5 you can always add 4½, and nobody has to ask what became of number 4.
Two positions can be compared with nothing else at hand, so:

- an element never moves, whatever is removed around it, and whatever has not arrived yet;
- a removed element leaves no entry behind, and there is nothing to clean up later;
- an element that is changed while its list is removed comes back where it was.

It is the way down the tree that a `Fugue` builds, written out in full. Each *hop* on that way has a side, an author, the author's run, and the number of a dot of the element.
A run is what one person adds going on from one spot. The dot makes a position unlike any other, and rests on nothing but that dots are never used twice.

**Three rules choose a new position,** and the sort order goes with them:

- **It hangs beside one of its two neighbours,** right of the one before or left of the one after: its author's own, or else the newer. So what somebody types in one go, forwards, backwards or
  in any order, stays in one piece, though another types at the same spot. To tell which is newer, a position carries its *age*: one more than that of the newer neighbour it was made beside.
- **It hangs as high in the tree as it fits.** If its author has a run there it goes on with that, and else it starts one. So a list that grows at an end stays flat, whoever adds to it.
- **Of several runs at one spot, the newer stands further out.** Without this the second rule finds no room.

If one neighbour is on the way to the other, only the spot beside the lower one is free, and the first rule does not choose.

The age comes last in the order: it counts only between two positions with the same hops, which no device makes unless it used a dot twice. If an age is wrong, no element moves and none is lost: runs may mix, and positions may get longer. The first version of these rules looked at neither age nor height. Two people's runs could mix,
and 300 people who each added one element made a position of 300 hops.

**One's own neighbour goes before a newer one,** for people who hear of each other while they type. Bob types, Ann adds something behind it, and Bob types on. Hung beside Ann's, his next
element would be the start of a new run, and what a third person typed could land inside his. The second version of the rules did that.

**What a removed element does leave is its hops,** inside the positions of elements that were put beside it. They go when those go. They stay few: a list of 100 in which three people made 10,000 moves
has 16 hops on average.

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

**Longer histories are drawn at random:** 20 actions by 4 people, up to five deep, 3,000 of them with gaps and 3,000 without. None was wrong.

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
- **A real `Quilter`.** `QuilterJsonCrdtTest` has that: messages lost, doubled and mixed up, two people who join late, and one who goes away and comes back with what they had stored. The encoding has its own test: a part of the search runs again with only bytes going from one to the other.
- **A device that restarts from an old copy** under its old name. It uses names twice, as everywhere in kuilt. If the two writes under one name are at different places, **both are lost, on every device.**
  At one place, two readers can differ for good. It takes no more than an app that is killed after `Quilter.mutate` has sent a write, and before the app has stored it. `ReplicaId` says how to avoid that.

The short runs are tests, and run in CI on every target but Apple's, which the nightly runs. The JVM has longer ones. The table was made once, on 2026-12-28, on the JVM, and the rows of the new document are of the
code that is built.

## What it costs

CBOR bytes, with device names of 36 characters and values of 8. Today's documents are written the way `JsonCrdt` says to. Measured once with a throwaway program, 2026-12-28.

| | Today | New |
|---|---|---|
| one value, written by 100 devices | 218,696 | 4,036 |
| an object of 100 fields, one of them rewritten by a second person | 45,439 | 2,508 |
| the message for that one field | 22,889 | 133 |
| the message that removes the object | 135 | 138 |
| a list of 300, added at the end | 92,625 | 6,074 |
| the message for one more element | 92,625 | 95 |
| the list with all 300 removed | 114,869 | 70 |

**What is never freed:** one number for each device that ever wrote, about 39 bytes each with these names. A key that one device wrote and removed 300 times leaves 61 bytes, and
a whole document that it removed leaves no more. Today the history of one value grows with the square of its writers (#4106).
So an app that takes a new id at each start pays for that id once: with ids of 71 bytes, one title written once a start took 7.5 kB after 100 starts and 30 kB after 400, where today's
document takes 405 kB and 6.1 MB. With one id for all starts it stays below 100 bytes.

**What a `set` or a remove costs** is the names of what it replaces, and not their content. They pack well if few people wrote them. A `set` over an object of 1,000 fields took 41 bytes where one person had written them,
426 where two had in turn, and 1,203 where fifty had. In the old `JsonCrdt` it did not depend on that at all, as it named nothing, and lost data for it.

**What a position costs** depends on how the list was made:

| How the list was made | Hops, average / most | Last message | Whole list |
|---|---|---|---|
| 300 at the end, by one person | 1 / 1 | 95 | 6,074 |
| 300 at the end, by two in turn | 1 / 1 | 141 | 6,116 |
| 300 at the front, by two in turn | 2 / 2 | 144 | 6,120 |
| **a sign-up list: 300 people add one each at the end** | 1 / 1 | 132 | 18,809 |
| the same, above a last line that stays last | 3 / 3 | 218 | 18,811 |
| the same, under a first line that stays first | 2 / 2 | 175 | 18,813 |
| 300 anywhere, by two people | 4.8 / 11 | 152 | 6,413 |
| a to-do list of 100, after 10,000 moves by three people | 16 / 34 | 165 | 2,800 |
| **300, always in the exact middle, by one person** | 150 / 300 | **996** | 6,394 |

**The exact middle is the worst case, and stays so.** Every element goes between the last two, so each hangs from the one before. A message grows by about 3 bytes for each
element. In memory and in the whole list the elements share their way, so there each costs one hop more, not 300. After 512 such elements the spot is full ([below](#three-limits)).
It is an unlikely list to make by hand. A program that would should write the whole list at once. In a list inside a list, a message carries the position of each element on its way too.

**Time:** an edit checks once, at its end, all that is under the top-level keys it wrote to. An edit that adds one 2,000th element took about 2 ms on a busy laptop, and a 500th in the exact middle about 1 ms.
One edit with 1,000 inserts into one list took 0.08 s, and one with 5,000 took 2.0 s: each insert copies the map of the list's elements and looks through it. Today's documents
also walk the whole list. The checks can be narrowed to the path when somebody needs it, with no change to bytes. Reading takes time in proportion to what is there: 2 µs for 40 lists inside each other.

## What changes on the wire

A document has an encoding of its own, written by hand (`DocumentSerializer`; `PackedDocumentWriter` lists every number):

- a **format number** first;
- each device's name **once**, in a table. A dot is then two small numbers;
- each text once, and after that by its number;
- the names in the history as **runs**: "Ann, every second one, eight of them". That is what makes a remove small, as each write makes more than one dot;
- the elements of a list in order, each with its age and only the part of its position that differs from the one before.

The order is fixed, so equal documents have equal bytes. Golden vectors hold them, on every target. Reading refuses what no document can hold: a name the history does not have, a name in two places, an empty place,
a position with no hops, a wrong order, a number left over. A text or a device name with half a surrogate pair is refused when somebody writes it, since each target would send something else for it.
Text in a message whose bytes are not UTF-8 would read as another one on each target too. Refusing that is up to the CBOR reader, for all of kuilt (#4812).

**Two things are read in more than one form, and written again in the one form:** runs that are cut in another way, and a field that comes twice. The document is the same, so nothing is lost or doubled.
Every NaN is written as the usual one.

**Another format is refused by its name.** An old `JsonCrdt` is known by its one field. A newer document is known by its number, which is read before anything else, as the rest may have another shape.

### What can be added later

The format number says what a reader has to know. **Whoever writes takes the lowest number that can hold the document.** So a document that does not use the new thing keeps its bytes, and an older
reader still reads it. A document that does use it is refused as a whole, and never misread. In a room with older members that is as bad as any unreadable state, so [session.md](session.md) decides when it may be used.

| Change | An older reader | Allowed |
|---|---|---|
| **a new kind of value:** a date, bytes, a large integer | keeps it, merges it and passes it on, byte for byte | yes, with the **same** number |
| a new kind of thing at a place, beside values, object and list, such as a text that several people type in | refuses a document that has one, and reads all others | yes, with the next format number |
| a second position for an element, so that it can move | the same | yes, with the next number |
| a higher limit on depth or hops | refuses a document that is past the old one | yes, with the next number, used only for such a document |
| a lower limit | goes on sending what is now refused | no |
| a new field beside the four, or a new meaning for a number, in the same format | skips it, or refuses it, as its settings say | no: use the next number |
| a better packing, another order, or runs cut in another way | the same document has other bytes, so whole states go back and forth for ever | only with a higher `needs`, which stops older members |

**A build can keep a value that it does not know,** because a value stands under its dot and merges by the dot alone. Each later kind is sent as its number, how many numbers and texts follow, and those. An app sees it as
`JsonValue.Newer`. It can copy it, but not make one or look inside, and `set` replaces it like any other value. Even a counter fits, if each device replaces only its own share and a reader adds them up.

**Who has an old build** goes on getting what each other member writes, up to that member's first change that needs the new format. After it nothing by that member arrives, not even what the old build could read, since
a `Quilter` never skips a change of one author. What the others write still arrives. Some earlier changes can be missed too: [session.md](session.md) lists when. So the document stays whole, but its parts are of different age.
The app learns it from `Quilter.peersAhead`. After the update, the next whole state brings everything.

### Three limits

**The depth of a place is the number of keys and elements on the path to it, the top-level key included. No place in the state, shown or hidden, is deeper than 100.** Without a limit, a device with much
stack could send a document that a device with little cannot merge, and it would fail again each time that it arrives. A write is refused if its path and its content together are deeper.

The greatest depth at which all of these worked on one stack: write, merge, remove, read, compare, encode and decode, in objects and in lists.

| | Worked | Failed |
|---|---|---|
| **macOS arm64, debug build, 512 KB** | **200** | 250 |
| JVM, 512 KB | 600 | 800 |
| JVM, 256 KB | 200 | 300 |
| wasm, Chrome | 1,000 for objects, 400 for lists | not reached |

So 100 leaves a factor of two. The two JVM rows were measured in a review, before there was an encoder. iOS, Android and release builds were not measured.

**A device's name has 1 to 256 bytes** of UTF-8, wherever it stands: in the history, in a dot or in a hop. A document names each device once, but every sort of a list compares names. A device with a longer name,
or with none, is refused when it writes.

**A position has at most 512 hops.** Hops cost a message its size, and a list its time to compare. A list gets there only if hundreds of elements each go right beside the last one:

| Habit, 1 to 3 people | Elements until the spot is full |
|---|---|
| anywhere in the list | never: 24 hops at most after 20,000 |
| anywhere within two of the middle | 2,331 to 2,850 |
| always beside the last one added, before or behind it | 1,017 to 1,162 |
| the exact middle | 512 |

`insert` first tries the usual place, then any other place on the way of either neighbour that lies between them. The order stays what everybody sees, but the new element may stand inside another's run. So **one element with 512 hops,
which a hostile device can send, does not close the spot before it or behind it,** and neither the front nor the end of the list. What can still close an end is an element whose numbers are the largest there are, until somebody removes it.

If nothing fits, `insert` refuses, with an exception of its own (`ListSpotFullException`), and changes nothing. In the exact middle no shorter position lies between the two neighbours, and any other place would break the promise that everybody
sees the element between them. **The way on is that one device `set`s the whole list again.** Each element then has one hop. It must be one device: each element is a new one, so if two do it, the list is there twice.
What somebody changes meanwhile in an old element stands beside the new one.

**Merging never passes a limit.** Each place and each position in the result is in one of the two documents. That is why there is no limit on a whole document, or on all hops together: two legal ones could then make an illegal one.

### What a hostile message can claim

The most that 1 MB of CBOR held, on the JVM with 512 MB, 2026-12-28. The times are for the JVM too:

| 1 MB of | How many | Memory | To decode | To read |
|---|---|---|---|---|
| **dots in the history** | 2,796,128 | **197 MB** | 0.13 s | 0 |
| elements with 512 hops each | 116,000 | 30 MB | 0.06 s | 0.02 s |
| elements with 1 hop each | 104,853 | 34 MB | 0.06 s | 0.02 s |
| fields | 104,854 | 44 MB | 0.07 s | 0.02 s |
| dots of one object | 524,267 | 38 MB | 0.08 s | 0 |
| values at one place | 349,511 | 25 MB | 0.06 s | 0.01 s |
| devices | 149,793 | 16 MB | 0.04 s | 0 |

- **A run has at most 8 dots,** so that three bytes cannot claim a million.
- **A false count is refused before anything is made for it,** and so are a position that is too long and a place that is too deep.
- **Elements that are read together share the way that they have in common,** in memory too. Two shared ways are compared by what follows, and a way keeps its hash. Without this the 512 hops took 221 MB, and on macOS far more.
- **Names can be chosen so that their hashes collide.** Kotlin's own map gets slow then on native and wasm, not on the JVM. That is so for every type in `:kuilt-crdt` (#4809).

A phone may get such a message twice, and merge the two. On macOS arm64, a release build, 2026-12-28:

| 1 MB, received twice and merged | One held | Two and their merge held | Most the process took | Time |
|---|---|---|---|---|
| elements with 512 hops each, all but the last alike | 69 MB | 193 MB | 221 MB | 1.0 s |
| elements with the same 512 hops | 69 MB | 182 MB | 232 MB | 1.1 s |
| dots in the history | 163 MB | 377 MB | 594 MB | 1.5 s |

**The history costs so much because each dot in it is kept by itself,** not because of its bytes. Keeping ranges in memory would mend it later, with no change to the bytes (#4813). A shorter run would make every honest remove larger, for good.

How large a message may be at all is not decided here. That is for whoever receives it.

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
| 3 | The encoding, its checks and golden vectors. The limits on depth, hops and names, in writing and in reading. | 450 lines |
| 4 | `JsonCrdt` becomes this. `JsonNode` goes. The tests of #3126 move to the real type. A test over a real `Quilter` with late joiners. `demo/workspace-state` moves. **Breaking.** | 300 new, 600 gone |
| 5 | `ORMap` takes only safe values. The roster example moves off `GCounter`. **Breaking.** Goes first. `JsonNode` stays an exception until 4. | 100 lines |
| 4b | `edit` becomes the only way to write, so that two writes cannot delete each other. In the same release as 4. **Breaking.** | 100 lines |
| 6 | The guide, the skill, the cookbook and the samples. | docs |

**0.8 does not wait for this.** `ORMap` is fixed and is in its floor. `JsonCrdt` is outside until a release has the new format ([session.md](session.md)), which is then fixed.

**The last PR before the tag of that release** takes `JsonCrdt` into the floor. In `kuilt-crdt.wire` its mark becomes `fixed`. In `DocumentSerializerTest` the golden vectors get a `// wire vectors:` name.
In `MergeCases.kt` the set `OUTSIDE_THE_FLOOR` becomes empty, and `updateMergeVectors` then writes its vector among the fixed ones. The sentences that say it is outside go: here, in [session.md](session.md), in [usage.md](../usage.md) and in [the guide](../../Writerside/topics/crdt-jsoncrdt-storing.md).
From then on none of these bytes can change, and neither can what two documents merge to.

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
- **At most 100 deep, at most 512 hops in a position, and at most 256 bytes in a device's name,** and a writer is refused at each ([why](#three-limits)). None can change without a new format number. Chosen in the work on PR 3 and
  agreed by its coordinator, 2026-12-28. @keddie has not ruled on them.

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
