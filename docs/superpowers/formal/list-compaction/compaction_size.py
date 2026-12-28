#!/usr/bin/env python3
"""What compaction frees, and what a compacted element costs, for texts edited in different ways (#4750).

Every insert is stable, so each rule compacts all that it may. "Kept whole", "today's entry" and "by name" are
CBOR as kotlinx-serialization writes it by default: maps with field names, of indefinite length. "Packed" is
the design's proposal. It is really written here, and read back, so its size is counted and not estimated.
"""
import random
import sys

from compaction_order import HEAD, Fugue, L, R

sys.setrecursionlimit(100_000)


class Doc:
    """One text, in reading order. An id is (clock, author), and seqs has its number among the author's own."""

    def __init__(self, clock=0, seq=0):
        self.order, self.kids, self.ops, self.seqs, self.removed = [], {HEAD: ([], [])}, {}, {}, set()
        self.clock, self.last, self.seq = clock, {}, seq

    def insert(self, who, left):
        self.clock += 1
        i = (self.clock, who)
        op = Fugue.mint(i, left, self.order, self.kids)
        self.ops[i] = op
        self.seqs[i] = self.last[who] = self.last.get(who, self.seq) + 1
        self.kids[i] = ([], [])
        self.kids[op[1]][op[2]].append(i)
        self.order.insert(self.order.index(left) + 1 if left != HEAD else 0, i)
        return i

    def seen(self):
        return [i for i in self.order if i not in self.removed]

    def delete_blocks(self, rnd, total):
        while len(self.removed) < total:
            seen = self.seen()
            at = rnd.randrange(len(seen))
            self.removed |= set(seen[at:at + rnd.randint(1, 30)])
        return self


def runs(n, seed):
    """Two authors take turns to type up to 40 characters, and delete blocks of up to 30 in between."""
    rnd, d = random.Random(seed), Doc()
    while d.clock < n:
        seen = d.seen()
        if rnd.random() < 0.6 or len(seen) < 30:
            who, at = rnd.choice((1, 2)), rnd.randrange(len(seen) + 1)
            left = seen[at - 1] if at else HEAD
            for _ in range(min(rnd.randint(1, 40), n - d.clock)):
                left = d.insert(who, left)
        else:
            at = rnd.randrange(len(seen))
            d.removed |= set(seen[at:at + rnd.randint(1, 30)])
    return d


def together(n, seed, in_turn):
    """Two authors type at the same time, each in a place of their own, and see each other's keys at once."""
    rnd, d = random.Random(seed), Doc()
    at = [d.insert(1, HEAD)]
    at.append(d.insert(2, at[0]))
    for k in range(n - 2):
        who = k % 2 if in_turn else rnd.randrange(2)
        at[who] = d.insert(who + 1, at[who])
        if rnd.random() < 1 / 30:
            at[who] = rnd.choice(d.order)
    return d.delete_blocks(rnd, n // 2)


def typos(n, seed):
    """One author, who takes 8 % of the keys back at once."""
    rnd, d, at = random.Random(seed), Doc(), HEAD
    for _ in range(n):
        i = d.insert(1, at)
        if rnd.random() < 0.08:
            d.removed.add(i)
        else:
            at = i
    return d


def scattered(n, seed, clock=0, seq=0):
    """Three authors insert one element at a time at random places, and half of them go again."""
    rnd, d = random.Random(seed), Doc(clock, seq)
    for _ in range(n):
        d.insert(rnd.randrange(1, 4), rnd.choice(d.order) if d.order else HEAD)
    d.removed = set(rnd.sample(d.order, n // 2))
    return d


def today(d):
    """What Fugue.compact purges, pass after pass: removed, and named by no insert that is left."""
    uses, stack, gone = {}, [], set()
    for o in d.ops.values():
        for n in {o[1], o[3]}:
            uses[n] = uses.get(n, 0) + 1
    stack = [i for i in d.removed if not uses.get(i)]
    while stack:
        i = stack.pop()
        gone.add(i)
        for n in {d.ops[i][1], d.ops[i][3]}:
            uses[n] -= 1
            if not uses[n] and n in d.removed:
                stack.append(n)
    return gone


def head(n):
    return 1 if n < 24 else 2 if n < 256 else 3 if n < 65536 else 5


def text(n):
    return head(n) + n


def by_name(d, name):
    """Bytes for each removed element: kept whole, today's entry, and the place with field names."""

    def ident(i):
        if i == HEAD:
            return 2 + 8 + 9 + 10 + 1 + 4 + 1
        return 2 + 8 + head(i[0]) + 10 + text(name) + 4 + head(d.seqs[i])

    def place(o):  # p, s and ro
        return 2 + ident(o[1]) + 2 + (6 if o[2] == R else 5) + (3 + ident(o[3]) if o[3] else 0)

    n = len(d.removed)
    gone = [d.ops[i] for i in d.removed]
    remove = [2 + 2 + 1 + 3 + ident(o[0]) for o in gone]
    insert = [2 + 2 + 1 + 3 + ident(o[0]) + 2 + 2 + place(o) for o in gone]  # one character
    return (sum(remove + insert) / n, sum(ident(o[0]) + ident(o[1]) for o in gone) / n,
            sum(ident(o[0]) + 2 + place(o) for o in gone) / n)


def pack(d, removed):
    """The places of [removed] by author and then by seq, and how many runs they made.

    A run is elements one author typed one after another: each is the right child of the one before, all have
    one right origin, and the clock grows by the same step. The clock step is there because it grows by more
    than one when somebody else types at the same time.
    """
    out, count = bytearray(), 0

    def put(n):
        while n > 127:
            out.append(n & 127 | 128)
            n >>= 7
        out.append(n)

    def signed(n):
        put(2 * n if n >= 0 else -2 * n - 1)

    def ref(i, own):  # 0 is no element, and author + 1 leaves room for the head
        if i is None or i == HEAD:
            return put(0 if i is None else 1)
        put(i[1] + 1)
        signed(own[0] - i[0])
        signed(d.seqs[own] - d.seqs[i] if i[1] == own[1] else d.seqs[i])

    authors = sorted({i[1] for i in removed})
    put(len(authors))
    for who in authors:
        ids = sorted((i for i in removed if i[1] == who), key=d.seqs.get)
        spans, k = [], 0
        while k < len(ids):
            end, step = k + 1, 0
            while end < len(ids):
                a, b = ids[end - 1], ids[end]
                next_step = b[0] - a[0]
                if (d.seqs[b] != d.seqs[a] + 1 or d.ops[b][1:] != (a, R, d.ops[ids[k]][3])
                        or step not in (0, next_step)):
                    break
                step, end = next_step, end + 1
            spans.append((k, end, step))
            k = end
        put(who)
        put(len(spans))
        clock = seq = 0
        for k, end, step in spans:
            i, last = ids[k], ids[end - 1]
            _, parent, side, right = d.ops[i]
            put(i[0] - clock)
            put(d.seqs[i] - seq)
            put(2 * (end - k) + side)
            if end - k > 1:
                put(step)
            ref(parent, i)
            ref(right, i)
            clock, seq = last[0], d.seqs[last]
        count += len(spans)
    return bytes(out), count


def unpack(data):
    """What pack wrote: id to its seq, parent, side and right origin, each id with its seq."""
    at, places = 0, {}

    def get():
        nonlocal at
        n = shift = 0
        while True:
            b = data[at]
            at += 1
            n |= (b & 127) << shift
            shift += 7
            if b < 128:
                return n

    def signed():
        n = get()
        return -(n + 1) // 2 if n & 1 else n // 2

    def ref(clock, who, seq):
        a = get()
        if a < 2:
            return None if a == 0 else HEAD
        c, s = clock - signed(), signed()
        return (c, a - 1), (seq - s if a - 1 == who else s)

    for _ in range(get()):
        who, spans, clock, seq = get(), get(), 0, 0
        for _ in range(spans):
            clock, seq = clock + get(), seq + get()
            n = get()
            step = get() if n > 3 else 0
            parent, right = ref(clock, who, seq), ref(clock, who, seq)
            side, n = n & 1, n >> 1
            places[(clock, who), seq] = (parent, side, right)
            for _ in range(n - 1):
                parent = (clock, who), seq
                clock, seq = clock + step, seq + 1
                places[(clock, who), seq] = (parent, R, right)
    assert at == len(data)
    return places


def main():
    n = 3000
    texts = (
        ("runs of one author at a time, 1", runs(n, 1)),
        ("runs of one author at a time, 2", runs(n, 2)),
        ("runs of one author at a time, 3", runs(n, 3)),
        ("two type at once, in turn", together(n, 5, True)),
        ("two type at once, uneven", together(n, 5, False)),
        ("8 % of keys taken back", typos(n, 6)),
        ("scattered", scattered(n, 7)),
        ("scattered, clocks in the millions", scattered(n, 7, 3_000_000, 1_000_000)),
    )
    print("text | removed | purged today | bytes for each removed element, author ids of 8 and of 36:"
          " kept whole, today's entry, by name, packed (runs)")
    for name, d in texts:
        data, count = pack(d, d.removed)
        own = lambda i: i if i is None or i == HEAD else (i, d.seqs[i])
        assert unpack(data) == {(i, d.seqs[i]): (own(d.ops[i][1]), d.ops[i][2], own(d.ops[i][3])) for i in d.removed}
        gone = len(d.removed)
        columns = []
        for size in (8, 36):
            authors = len({i[1] for i in d.ops}) * text(size)
            columns.append(", ".join(f"{b:.0f}" for b in by_name(d, size)) + f", {(len(data) + authors) / gone:.1f}")
        print(f"{name:33} | {100 * gone // n} % | {100 * len(today(d)) // gone} % | {' | '.join(columns)} ({count})")


if __name__ == "__main__":
    main()
