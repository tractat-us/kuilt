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
A log or a room that uses an `Rga` has this fault today, and so has an array in a `JsonCrdt`. [`session.md`](session.md) names only `Fugue` as outside the floor.

## How it was tested

[`list-compaction/`](../superpowers/formal/list-compaction/README.md) plays every history of 7 steps with two copies, and long random ones with
three. Copies compact at any moment, at the same time too, and merge in any order.

| What a compacted element leaves | Does a visible element move? |
|---|---|
| its parent (today) | **yes**, in 7 steps, for both types |
| its parent and its side, as #4750 first suggested | **yes**, in 7 steps |
| its whole place | no, up to 9 steps with two copies, and 8 with three for `Fugue` |

This is a search in small scopes and no proof for all lists. The idea above is why it should hold beyond them. Nothing moves up any more, so
the one claim left is that a new element never makes the old ones change places. The search also runs with no compaction at all, which checks that claim, and it passes.

## What changes

- **`FugueOp.Compact` holds `id → place`,** a place being the parent, the side and the right origin.
- **Both types build their tree from the inserts and the places.** An element with only a place is never visible, and `Rga.sequence` and `Rga.tombstones` leave it out.
  If its place names something this copy has never had, it goes to the front, as an insert does.
- **An element may be compacted while others hang from it.** The fourth condition of `compact` goes: *no surviving tree anchor* in `Fugue`, *no
  surviving local successor* in `Rga`. It was there to protect the order, and did not.
- **When two records of one id disagree,** the higher place wins, as #4743 has it for parents.
- **A log keeps one record of places** and joins every new one to it, so that the packed form below can pack them all.

Two copies that compact at the same time write the same place for the same element, since an insert never changes. So their records are a plain union.

## What it costs

Measured on text that two authors typed in runs of up to 40 characters, deleting blocks of up to 30. 3,000 characters went in, and between 44 and 58 % of
them came out. Sizes are bytes of CBOR for each removed element, for an author id of 8 and of 36 characters:

| | 8 | 36 |
|---|---|---|
| Kept whole: the insert and its `Remove` | 185 | 299 |
| Today's record, which has the parent only | 77 | 135 |
| The whole place, written the way today's record is | 128 | 214 |
| **The whole place, packed** | **3** | **3** |

**Packed** means two things. Each author is named once, and ids refer to it by number. And a run is written once, with its length: elements typed one after
another have ids that count up, each is the right child of the one before, and all have one right origin. An element that stands alone costs about 27 bytes.
The packed row is computed, not built. The first two agree with kuilt's own serializer to within 6 bytes.

**Compaction frees more than today.** It drops the value, the insert and the `Remove` of every removed element. Today it cannot touch one that another
hangs from, and in typed text each character hangs from the one before. So only 42 to 49 % of the removed elements went in these runs, and now all do.

**What it does not free is the place.** Today's record is never dropped either, so this is no step back. But the list still grows a little with every element there ever
was, and reading gets slower with it: a rebuild sorts all of them, where today it sorts the ones that are left.

## Logs already stored

- **A log that was never compacted** reads as before. Inserts and removals keep their bytes.
- **A compacted `Rga` log** is read. The old record has all that is needed, so this takes a few lines. The order can change once, back to the
  one from before the compaction.
- **A compacted `Fugue` log is refused by name.** The side and the right origin are gone, so nothing can restore the order. The new record takes a new
  tag, and the old one fails with a message that says an older build compacted this log.

## Tests

- The four steps and the second way of #4750, and the two rows above.
- A random test for each type: three copies insert, remove, compact and merge, and no pair of visible elements is ever read both ways. The rig is
  today's rule, which has to fail.
- The lattice laws over compacted states, and equal bytes for equal states.
- Vectors for the packed record: a run, an element alone, two authors. Vectors for an old `Rga` record, and for the refusal.
- A list of 100,000 elements, all but one compacted, is read without overflowing the stack.

## To decide

1. **May the place stay for ever?** *Recommended: yes.* To drop it, every copy would have to know that no other can still name it. One phone that is away
   holds that up for as long as it is away. It can be added later behind a higher `needs`.
2. **The packed form, or field names as today?** *Recommended: packed, for both types.* It is more code, and its bytes are fixed from 0.8 on. With field names
   a place costs more than today's record.
3. **`Rga` too, before 0.8?** *Recommended: yes.* Logs and `JsonCrdt` use it, and the floor would keep its fault for good.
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
