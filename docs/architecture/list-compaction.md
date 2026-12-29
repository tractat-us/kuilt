# Clearing up a shared list: what a deleted word leaves behind

Two people edit one list. One deletes a word, and some time later the list throws the word away to save space. The
words that are left must stay in the order both people see. So something of the deleted word has to stay. This page says what, why
less is not enough, and what it costs.

**Status: accepted and built for `Fugue` and `Rga` (#4750, 2026-12-28).** From kuilt 0.8 on, the bytes and the order below are fixed.

## The idea

**A removed element keeps its place and loses its value.** Its place is what its insert said about where it goes: the parent, the side
and the right origin in a `Fugue`, the predecessor in an `Rga`. The tree is always built from every element there ever was.
So throwing a value away cannot change the order. An insert that names the removed element finds it, whether it comes before the clean-up or after.

Before, a compacted element left only its parent, and its children moved up to that parent. There they were sorted among elements they were never beside.
No rule for that sorting can work from what was left, because the place they hung from was gone. Both types read a wrong order then, with one author and two copies:

| Type | The list | One copy removes and compacts | Was read after the merge |
|---|---|---|---|
| `Rga` | `[2, 1, 3]` | `1`, not having seen `3` | `[3, 2]` |
| `Fugue` | `[2, 3, 1]` | `2`, not having seen `3` | `[1, 3]` |

The log of `:kuilt-otel` is an `Rga`. A list in a `JsonCrdt` was one too, and is not any more ([`json-document.md`](json-document.md)).

## How the rule was tested

[`list-compaction/`](../superpowers/formal/list-compaction/README.md) plays every history of 7 steps with two copies, and long random ones with
three. Copies compact at any moment, at the same time too, and merge in any order.

| What a compacted element leaves | Does a visible element move? |
|---|---|
| its parent (the old rule) | **yes**, in 7 steps, for both types |
| its parent and its side, as #4750 first suggested | **yes**, in 7 steps |
| its whole place | no, up to 9 steps with two copies, and 8 with three for `Fugue` |

These are small scopes and no proof. The reason it should hold beyond them is short: a compacted element with its whole place
builds the same tree as its insert and its removal did. So the list is always the one that would be read had nothing been thrown away. A second check compares the
two lists after every op, with each op sent by itself and in any order, and finds no difference.

The right origin is needed too, though the small scopes cannot show it. That takes six inserts, and a list that then reads `L y N Z P` where it read
`L N y Z P`. The search has that history written out, and a rule without the right origin that has to fail.

`CompactionKeepsPlacesTest` runs the same histories on the Kotlin code, and random ones against a copy that never compacts.

## The rules

- **`RgaOp.Compact` holds `id → predecessor`, and `FugueOp.Compact` holds `id → FuguePlace`,** a place being the parent, the side and the right origin.
- **Both types build their tree from the inserts and the places.** An element with only a place is never visible, and `Rga.sequence` and `Rga.tombstones` leave it out.
  If its place names something this copy has never had, it goes to the front, as an insert does.
- **A copy that receives a compaction counts the ids in it in its clock.** A `Fugue` insert can name a compacted element. If the clock
  were behind, the new id would be no newer than the one it names, and `insertAt` would throw.
- **An element may be compacted while others hang from it.** `compact` asks only that the element is removed, that every member has its insert, and that this copy has heard of everything.
- **When two records of one id disagree,** the higher place wins. Only a faulty peer brings that about, since an insert never changes.
- **A log keeps one record of places** and joins every new one to it. A stored log with several is joined when it is
  read, or two equal states would have different bytes. So `Rga.opCount` no longer grows with each compaction, and who cuts a log into pieces by its size counts `compactedIds` as well.

## The packed form

The record is written as two lists: the authors, each named once, and whole numbers. Per author come the runs, sorted by the author's own count, and
most numbers are differences. A run is written once, with its length and its clock step: each element is the right child of the one before, and all have
one right origin. The step is there because the clock grows by two when somebody else types at the same time. `PackedPlaces.kt` has the format, and
`CompactedPlacesWireTest` its vectors.

**A run stops at 32 elements** and the next one follows. Each run takes at least four numbers, and lengths are checked before anything is made of them. So a message of 1 MB can ask
for some five million places at most, and not for a billion. The limit adds 0.03 bytes for each element in the texts below.

**It is a list of numbers and not a string of bytes.** A byte string would be 11 to 15 % smaller in two samples. But the default CBOR writes one only for a property marked
`@ByteString`, which would put `kotlinx-serialization-cbor` in the main source of `:kuilt-crdt`. And in JSON the record could no longer be read by a person. It was decided on 2026-12-28 that the numbers stay.

## What it costs

Bytes for each removed element of a `Fugue`, in texts of 3,000 characters, with author ids of 8 characters. An `Rga` place is smaller, as it has one name in it:

| How the text was edited | Not compacted | Old record | Place, with field names | **Place, packed** |
|---|---|---|---|---|
| Two take turns to type runs, and delete blocks | 185 | 77 | 128 | **1.7** |
| Two type at the same time, strictly in turn | 185 | 77 | 129 | **1.7** |
| Two type at the same time, unevenly | 186 | 77 | 129 | **5.6** |
| One types, and takes 8 % of the keys back at once | 184 | 78 | 127 | **9.3** |
| Three insert single characters anywhere | 165 | 77 | 109 | **12.4** |
| The same, with clocks in the millions | 182 | 86 | 121 | **15.1** |

Longer author ids cost the first three columns 60 to 115 bytes more, and the packed one nothing. [`compaction_size.py`](../superpowers/formal/list-compaction/compaction_size.py)
counts these.

**Compaction frees more than it did.** It drops the value, the insert and the `Remove` of every removed element. The old rule could not touch one that another
hung from, and in typed text each character hangs from the one before. So it freed 42 to 49 % of the removed elements in the first text, about 30 % when two
typed at once, and none of the typos.

**What it does not free is the place,** so a list grows a little with every element there ever was. The old record was never dropped either.

- *Bytes:* a million removed elements take 2 to 15 MB.
- *Memory:* about 320 MB on the JVM for a million in a `Fugue` once it is read: 116 bytes for each place and 206 for its node in the tree.
- *Reading time:* a `Fugue` tree is built from all of them, not from the ones that are left. For 100,000 elements, half of them compacted, that takes 0.05 to 0.13 s on a laptop, about what
  it took before. It happens after each remote change, when the list is next read. An `Rga` looks up only the places that lead to an element that is left.

## Logs already stored

- **A log that was never compacted** reads as before. Inserts and removals keep their bytes.
- **A compacted `Rga` log** is read. The old record has all that is needed. The order can change once, back to the
  one from before the compaction. An older build cannot read a log that this one compacted, so
  `ProtocolVersion` goes to 29 and lets no older build into a room.
- **A compacted `Fugue` log is refused by name.** The side and the right origin are gone from it. The order is still right as long as no insert that is left names a compacted
  element. That was so in 7,357 of 17,479 random compacted logs. In 3,802 of the other 10,122 the order was wrong, and the log cannot say whether it is one of them. A copy that still has the insert has
  the whole place. No published module stores a `Fugue` by itself, so this reaches only an app that does.

## When an element may be compacted

Once every live member has had its value (the stable cut). The order does not ask for that: the search passes with no condition but the removal. The cut is for the value, which each
member shows or archives (`:kuilt-bolt`) before it goes.

A copy does not have to have heard of every write there is. `compact` asked for that until #4829, and it could stop the clean-up for good: a phone told the others of a write, died before the write
itself was out, and nobody could ever send it. In random histories, a phone's last writes arrive after two clean-ups, or between them, and stand where they would have stood without.

## Settled — don't reopen

@keddie ruled on all four on 2026-12-28.

1. **The place stays for ever.** To drop it, every copy would have to know that no other can still name it. One phone that is away
   holds that up for as long as it is away. For `Rga` it can be added later, behind a higher `needs`, since a new insert only ever names a visible element. **For `Fugue` this is final**
   as `insertAt` stands: a new insert may name a compacted element as its parent or right origin at any time, so "all have it" is never enough. To free a place, `insertAt` would have to choose
   other elements to name, and something would still have to keep the old id out.
2. **The packed form, for both types.** With field names a place costs more than the old record did.
3. **`Rga` too, before 0.8.** Logs use it, and `JsonCrdt` did then, and the floor would have kept its fault for good.
4. **A compacted `Fugue` log from before is refused,** as above.

## Open

- **`Rga.dropWindow` still moves elements.** It drops elements in view, and its floor keeps no place for a device's own. That is its contract, and this page does not change it. What it
  drops of other authors does keep its place.

## Rejected

- **Record the side as well** (#4750). It fails the search. A child that moved up still has to be sorted among new siblings.
- **Give the children new inserts when their parent goes.** An insert on its way still names the old parent, and two copies that compact different elements would write different ones.
- **Compact only what no copy can still name.** A removal has no number of its own, so nobody can tell when all have it. And in typed text most removed elements have
  children for good.
