#!/usr/bin/env python3
"""What compaction frees, and what a compacted element costs, for one edited text (#4750).

Two authors take turns to type runs of characters at random places and to delete blocks of them. Every
insert is then stable, so each rule compacts all that it may. Sizes are CBOR as kotlinx-serialization
writes it by default: maps with field names, of indefinite length. The packed form is this page's proposal.
"""
import random
import sys

from compaction_order import EMPTY, HEAD, Fugue, L, R

sys.setrecursionlimit(100_000)
LONG_MIN = -(2 ** 63)


def head(n):
    return 1 if n < 24 else 2 if n < 256 else 3 if n < 65536 else 5


def text(n):
    return head(n) + n


def edit(inserts, seed):
    """The inserts and the removed ids of one text. Keeps its own reading order, so that long texts are quick."""
    rnd = random.Random(seed)
    order, kids, removed, ops, seqs = [], {HEAD: ([], [])}, set(), {}, {}
    clock = 0
    while clock < inserts:
        seen = [i for i in order if i not in removed]
        if rnd.random() < 0.6 or len(seen) < 30:
            who = rnd.choice((1, 2))
            at = rnd.randrange(len(seen) + 1)
            left = seen[at - 1] if at else HEAD
            for _ in range(min(rnd.randint(1, 40), inserts - clock)):
                clock += 1
                i = (clock, who)
                op = Fugue.mint(i, left, order, kids)
                ops[i] = op
                seqs[i] = seqs.get(who, 0) + 1
                seqs[who] = seqs[i]
                kids[i] = ([], [])
                kids[op[1]][op[2]].append(i)
                order.insert(order.index(left) + 1 if left != HEAD else 0, i)
                left = i
        else:
            at = rnd.randrange(len(seen))
            removed |= set(seen[at:at + rnd.randint(1, 30)])
    return ops, removed, seqs


def today(ops, removed):
    """What Fugue.compact purges, pass after pass: removed, and named by no insert that is left."""
    left, gone = dict(ops), set()
    while True:
        named = {n for o in left.values() for n in (o[1], o[3])}
        now = [i for i in removed if i in left and i not in named]
        if not now:
            return gone
        for i in now:
            del left[i]
            gone.add(i)


def sizes(ops, removed, seqs, name):
    def ident(i):
        if i == HEAD:
            return 2 + 8 + 9 + 10 + 1 + 4 + 1
        return 2 + 8 + head(i[0]) + 10 + text(name) + 4 + head(seqs[i])

    def side(s):
        return 6 if s == R else 5

    def full(o):  # an Insert of one character, and its Remove
        ro = 3 + ident(o[3]) if o[3] else 0
        insert = 2 + 2 + 1 + 3 + ident(o[0]) + 2 + 2 + 2 + ident(o[1]) + 2 + side(o[2]) + ro
        return insert + 2 + 2 + 1 + 3 + ident(o[0])

    def named(o):  # the place in the style of today's op: id to a map of p, s and ro
        ro = 3 + ident(o[3]) if o[3] else 0
        return ident(o[0]) + 2 + 2 + ident(o[1]) + 2 + side(o[2]) + ro

    def short(i):  # an id as [lamport, author, seq]: the author is a place in a list
        return 1 if i is None or i == HEAD else 1 + head(i[0]) + 1 + head(seqs[i])

    gone = sorted(removed)
    runs, prev = [], None
    for i in gone:
        o = ops[i]
        if (prev and i[1] == prev[0][1] and i[0] == prev[0][0] + 1 and seqs[i] == seqs[prev[0]] + 1
                and o[1] == prev[0] and o[2] == R and o[3] == prev[3]):
            runs[-1][1] += 1
        else:
            runs.append([o, 1])
        prev = o
    packed = 2 * text(name) + 8 + sum(1 + short(o[0]) + short(o[1]) + 1 + short(o[3]) + head(n) for o, n in runs)
    n = len(gone)
    return (sum(full(ops[i]) for i in gone) / n, sum(ident(i) + ident(ops[i][1]) for i in gone) / n,
            sum(named(ops[i]) for i in gone) / n, packed / n, len(runs))


def main():
    print("inserts removed | purged today, purged by place | author id | bytes for each removed element:"
          " kept whole, today's entry, place by name, place packed")
    for seed in (1, 2, 3):
        ops, removed, seqs = edit(3000, seed)
        for name in (8, 36):
            whole, entry, by_name, packed, runs = sizes(ops, removed, seqs, name)
            print(f"{len(ops)} {len(removed)} | {len(today(ops, removed))}, {len(removed)} | {name} | "
                  f"{whole:.0f}, {entry:.0f}, {by_name:.0f}, {packed:.1f} ({runs} runs)")


if __name__ == "__main__":
    main()
