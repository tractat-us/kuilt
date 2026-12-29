# Clearing up a list without moving anything

When somebody deletes a word, the list keeps a small mark where it stood. Compaction throws the word away
later. This search asks whether that can ever move the words that are left (#4750). The design it tests is
[`list-compaction.md`](../../../architecture/list-compaction.md).

`compaction_order.py` plays every history of a few steps: insert, remove, compact, merge. It notes each pair of elements that
some replica reads, and in which order. A history fails if one pair is read both ways. The tree and its sort are
copied from `Fugue.kt` and `Rga.kt`.

```bash
python3 compaction_order.py          # 30 s; exits 1 on an unexpected answer
python3 compaction_order.py --deep   # the rule in larger scopes, about 90 s
python3 compaction_size.py           # what each form costs in bytes, 1 s
```

## Results (2026-12-28)

Two replicas, at most four inserts and two removes, 7 steps, every history. Then 1,500 random histories of 30
steps, with three replicas, nine inserts and five removes.

| Rule: what a compacted element leaves | Every history | Random histories that fail |
|---|---|---|
| `Fugue`, nothing is compacted | none fails | 0 |
| `Fugue`, its parent (the rule until 2026-12-28) | **fails after 7 steps** | 193 |
| `Fugue`, its parent and side (first suggested in #4750) | **fails after 7 steps** | 175 |
| `Fugue`, its parent and side, and it stays in the tree | none fails, 72,996 states | **7** |
| **`Fugue`, its whole place** (the rule now) | none fails, 59,116 states | 0 |
| `Fugue`, its whole place, compacted at any time | none fails, 73,015 states | 0 |
| `Rga`, nothing is compacted | none fails | 0 |
| `Rga`, its predecessor, and children move up (until then) | **fails after 7 steps** | 180 |
| **`Rga`, its predecessor, and it stays in the tree** (the rule now) | none fails, 70,995 states | 0 |

With `--deep`, "compacted at any time" also holds for 9 steps with two replicas, for both types, and for
`Fugue` with three replicas and 8 steps (2,804,505 states).

The rule without the right origin passes every short history, so the rows above would hardly notice its loss. The script therefore has one history
of six inserts that needs it. `P` is there, `L` goes before it, and `Z` goes before `P` by someone who has not seen `L`. Then `M` goes after `L` and `y` after `M`, by someone who sees
`Z`, and `N` goes after `L` by someone who does not. All read `L N y Z P`. When `M` is removed and compacted, the whole place keeps that, and without the right origin it reads `L y N Z P`.

## Op by op, against a list that forgets nothing

A merge above takes the other replica's whole state. Here each op travels by itself between three or four replicas, and any removed element may be compacted at any time. After each step the list
is compared with the one from the same ops when nothing is thrown away. Of 1,000 random histories, so many read another list:

| Rule | Causal order | Any order |
|---|---|---|
| `Fugue`, its parent (the old rule) | 706 | |
| `Fugue`, its parent and side, and it stays in the tree | | 37 |
| `Fugue`, its whole place | 0 | 0 |
| `Rga`, its predecessor, and children move up (the old rule) | 614 | |
| `Rga`, its predecessor, and it stays in the tree | 0 | 0 |

A replica here counts the compacted ids in its clock. `Fugue.applyCompact` did not do that before. With that switched off, 96 of 1,000 histories with
the whole place make an insert that names an id no older than its own, which `FugueOp.Insert` refuses. So that was changed too.

## What it leaves out

- **Faulty peers.** Every op here comes from `insertAt`.
- **`Rga.dropWindow`.** It drops elements that are still visible, and its floor keeps no place for a device's own.
- **The Kotlin.** The code is checked by its own tests. This page says only that the rule is right in these scopes.
