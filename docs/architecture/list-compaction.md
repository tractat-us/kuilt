# Clearing up a shared list: what a deleted word leaves behind

Two people edit one list. One deletes a word, and some time later the list throws the word away to save space. The
words that are left must stay in the order both people see. Today they can change places (#4750). This page says what a
deleted word has to leave behind so that nothing moves, and what that costs.

**Status: proposed, not built.** It changes bytes and the order that is read, so it has to land before kuilt 0.8 fixes both.
What needs a decision is under [To decide](#to-decide).

## The idea

**A removed element keeps its place and loses its value.** Its place is what its insert said about where it goes: the parent, the side
and the right origin in a `Fugue`, the predecessor in an `Rga`. The tree is then always built from every element there ever was.
So throwing a value away cannot change the order. An insert that names the removed element finds it, whether it comes before the clean-up or after.

Today a compacted element leaves only its parent, and its children move up to that parent. There they are sorted among elements they were never beside.
No rule for that sorting can work from what is left, because the place they hung from is gone.

## `Rga` has the same fault

Issue #4750 says this of `Fugue` only. Both were run on the JVM on 2026-12-28, with one author and two copies:

| Type | The list | One copy removes and compacts | Read after the merge |
|---|---|---|---|
| `Rga` | `[2, 1, 3]` | `1`, not having seen `3` | `[3, 2]` |
| `Fugue` | `[2, 3, 1]` | `2`, not having seen `3` | `[1, 3]` |

An `Rga` already keeps the whole place in `RgaOp.Compact`, since the predecessor is all that places an element there. So only the reading has to change.
A log or a room that uses an `Rga` has this fault today. A list in a `JsonCrdt` no longer has it, as it is not an `Rga` any more ([`json-document.md`](json-document.md)).

## How it was tested

[`list-compaction/`](../superpowers/formal/list-compaction/README.md) plays every history of 7 steps with two copies, and long random ones with
three. Copies compact at any moment, at the same time too, and merge in any order.

| What a compacted element leaves | Does a visible element move? |
|---|---|
| its parent (today) | **yes**, in 7 steps, for both types |
| its parent and its side, as #4750 first suggested | **yes**, in 7 steps |
| its whole place | no, up to 9 steps with two copies, and 8 with three for `Fugue` |

These are small scopes and no proof. The reason it should hold beyond them is short: a compacted element with its whole place
builds the same tree as its insert and its removal did. So the list is always the one that would be read had nothing been thrown away. A second check compares the
two lists after every op, with each op sent by itself and in any order, and finds no difference.

The right origin is needed too, though the small scopes cannot show it. That takes six inserts, and a list that then reads `L y N Z P` where it read
`L N y Z P`. The search has that history written out, and a rule without the right origin that has to fail.

## What changes

- **`FugueOp.Compact` holds `id → place`,** a place being the parent, the side and the right origin.
- **Both types build their tree from the inserts and the places.** An element with only a place is never visible, and `Rga.sequence` and `Rga.tombstones` leave it out.
  If its place names something this copy has never had, it goes to the front, as an insert does.
- **A copy that receives a compaction counts the ids in it in its clock.** `applyCompact` does not do so today, in either type, though reading the same state from bytes does. With
  the new rule a `Fugue` insert can name a compacted element. If the clock is behind, the new id is no newer than the one it names, and `insertAt` throws.
  `Quilter` sends states and not single ops, so only a caller of `apply` can meet this.
- **An element may be compacted while others hang from it.** The fourth condition of `compact` goes: *no surviving tree anchor* in `Fugue`, *no
  surviving local successor* in `Rga`. It was there to protect the order, and did not.
- **When two records of one id disagree,** the higher place wins, as #4743 has it for parents.
- **A log keeps one record of places** and joins every new one to it, so that the packed form below can pack them all. A stored log with several is joined when it is
  read, or two equal states would have different bytes.

Two copies that compact at the same time write the same place for the same element, since an insert never changes. So their records are a plain union.

## What it costs

Bytes for each removed element of a `Fugue`, in texts of 3,000 characters, with author ids of 8 characters. An `Rga` place is smaller, as it has one name in it:

| How the text was edited | Kept whole | Today's record | Place, with field names | **Place, packed** |
|---|---|---|---|---|
| Two take turns to type runs, and delete blocks | 185 | 77 | 128 | **1.5** |
| Two type at the same time, strictly in turn | 185 | 77 | 129 | **1.4** |
| Two type at the same time, unevenly | 186 | 77 | 129 | **4.9** |
| One types, and takes 8 % of the keys back at once | 184 | 78 | 127 | **8.9** |
| Three insert single characters anywhere | 165 | 77 | 109 | **10.5** |
| The same, with clocks in the millions | 182 | 86 | 121 | **11.7** |

Longer author ids cost the first three columns 60 to 115 bytes more, and the packed one nothing.

**Packed** means sorted by author, and then by each author's own count. Each author is named once, and other numbers are written as differences. A run is written
once, with its length and its clock step: each element is the right child of the one before, and all have one right origin. The step is there because the clock
grows by two when somebody else types at the same time. [`compaction_size.py`](../superpowers/formal/list-compaction/compaction_size.py) writes this form and reads it back.

**Compaction frees more than today.** It drops the value, the insert and the `Remove` of every removed element. Today it cannot touch one that another
hangs from, and in typed text each character hangs from the one before. So today frees 42 to 49 % of the removed elements in the first text, about 30 % when two
type at once, and none of the typos.

**What it does not free is the place,** so a list grows a little with every element there ever was. Today's record is never dropped either.

- *Bytes:* a million removed elements take 1.5 to 12 MB.
- *Memory:* about 300 MB on the JVM for that million once it is read: 116 bytes for each place and 190 for its node in the tree.
- *Reading time:* the tree is built from all of them, not from the ones that are left. For 100,000 elements that took 0.12 to 0.16 s on a laptop. It happens after each remote change, when the list is next read.

## Logs already stored

- **A log that was never compacted** reads as before. Inserts and removals keep their bytes.
- **A compacted `Rga` log** is read. The old record has all that is needed, so this takes a few lines. The order can change once, back to the
  one from before the compaction. Until all have updated, an old build and a new one can read such a log in different orders.
- **A compacted `Fugue` log is refused by name.** The side and the right origin are gone from it. The order is still right as long as no insert that is left names a compacted
  element. That was so in 7,357 of 17,479 random compacted logs. In 3,802 of the other 10,122 the order was wrong, and the log cannot say whether it is one of them. A copy that still has the insert has
  the whole place. The new record takes a new tag, and the old one fails with a message that says an older build compacted this log.
  No published module stores a `Fugue` by itself, so this reaches only an app that does.

## Tests

- The four steps and the second way of #4750, the two rows above, and the six inserts that need the right origin.
- For each type, a compaction that arrives by itself at an empty copy: its next id is the one that the decoded state gives. For `Fugue`, that next insert names the compacted element.
- A random test for each type: three copies insert, remove, compact and merge, and no pair of visible elements is ever read both ways. The rig is
  today's rule, which has to fail.
- The lattice laws over compacted states, and equal bytes for equal states.
- After every op, the same list as a copy that never compacts.
- Vectors for the packed record: a run, a run with a clock step of two, an element alone, two authors. Vectors for an old `Rga` record, for two of them in one log, and for the refusal.
- A list of 100,000 elements, all but one compacted, is read without overflowing the stack.

## To decide

1. **May the place stay for ever?** *Recommended: yes.* To drop it, every copy would have to know that no other can still name it. One phone that is away
   holds that up for as long as it is away. For `Rga` it can be added later, behind a higher `needs`, since a new insert only ever names a visible element. **For `Fugue` this decision is final**
   as `insertAt` stands: a new insert may name a compacted element as its parent or right origin at any time, so "all have it" is never enough. To free a place, `insertAt` would have to choose
   other elements to name, and something would still have to keep the old id out.
2. **The packed form, or field names as today?** *Recommended: packed, for both types.* It is more code, and its bytes are fixed from 0.8 on. With field names
   a place costs more than today's record.
3. **`Rga` too, before 0.8?** *Recommended: yes.* Logs use it, and the floor would keep its fault for good.
4. **Refuse a compacted `Fugue` log?** *Recommended: yes,* as above.

## Open

- **When may an element be compacted?** The order no longer depends on it: the search passes with no condition but the removal. The stable cut still gives every member the
  value before it goes, which an archive (`:kuilt-bolt`) wants. The condition that this copy has heard of everything (`frontierMax`) seems to protect nothing any more. It stays
  in the first version, which leaves the callers of `compact` as they are.
- **`Rga.dropWindow` still moves elements.** It drops elements in view, and its floor keeps no place for them. That is its contract, and this page does not change it.

## Rejected

- **Record the side as well** (#4750). It fails the search. A child that moved up still has to be sorted among new siblings.
- **Give the children new inserts when their parent goes.** An insert on its way still names the old parent, and two copies that compact different elements would write different ones.
- **Compact only what no copy can still name.** A removal has no number of its own, so nobody can tell when all have it. And in typed text most removed elements have
  children for good.
