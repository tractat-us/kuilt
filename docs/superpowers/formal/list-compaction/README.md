# Clearing up a list without moving anything

When somebody deletes a word, the list keeps a small mark where it stood. Compaction throws the word away
later. This search asks whether that can ever move the words that are left (#4750). The design it tests is
[`list-compaction.md`](../../../architecture/list-compaction.md).

`compaction_order.py` plays every history of a few steps: insert, remove, compact, merge. It notes each pair of elements that
some replica reads, and in which order. A history fails if one pair is read both ways. The tree and its sort are
copied from `Fugue.kt` and `Rga.kt`.

```bash
python3 compaction_order.py          # 15 s; exits 1 on an unexpected answer
python3 compaction_order.py --deep   # the proposed rule in larger scopes, about 90 s
python3 compaction_size.py           # what each form costs in bytes
```

## Results (2026-12-28)

Two replicas, at most four inserts and two removes, 7 steps, every history. Then 1,500 random histories of 30
steps, with three replicas, nine inserts and five removes.

| Rule: what a compacted element leaves | Every history | Random histories that fail |
|---|---|---|
| `Fugue`, nothing is compacted | none fails | 0 |
| `Fugue`, its parent (today) | **fails after 7 steps** | 193 |
| `Fugue`, its parent and side (first suggested in #4750) | **fails after 7 steps** | 175 |
| `Fugue`, its whole place | none fails, 59,116 states | 0 |
| `Fugue`, its whole place, compacted at any time | none fails, 73,015 states | 0 |
| `Rga`, nothing is compacted | none fails | 0 |
| `Rga`, its predecessor, and children move up (today) | **fails after 7 steps** | 180 |
| `Rga`, its predecessor, and it stays in the tree | none fails, 70,995 states | 0 |

With `--deep`, "compacted at any time" also holds for 9 steps with two replicas, for both types, and for
`Fugue` with three replicas and 8 steps (2,804,505 states).

## What it leaves out

- **Ops that arrive one by one and out of order.** A merge here takes the other replica's whole state. An insert that comes before
  its parent stands at the front until the parent is there, with or without compaction.
- **Faulty peers.** Every op here comes from `insertAt`.
- **`Rga.dropWindow`.** It drops elements that are still visible, and its floor keeps no place for them.
- **The Kotlin.** The code is checked by its own tests. This page says only that the rule is right in these scopes.
