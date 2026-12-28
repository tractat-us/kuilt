#!/usr/bin/env python3
"""Does compaction ever move two visible elements? An exhaustive search over small histories (#4750).

Two or three replicas insert, remove, compact and merge, in every order up to a number of steps. Every
list any replica reads is written down as ordered pairs. A history fails when one pair is read both ways.

The tree and its sort are those of Fugue.kt and Rga.kt. What a compacted element leaves behind is the rule:

  none     nothing is ever compacted. Must pass: it checks the search and the list itself.
  today    its parent. Its children move up to the nearest ancestor left, and keep their own side.
  side     its parent and side. Its children move up and take its side: what #4750 first suggested.
  place    all that places it (parent, side, right origin). It stays in the tree and is not read.

"barrier" allows a compaction only when every replica holds the insert, as the stable cut does. An insert the
compactor has not heard of never stops it: that is what a peer's silence looks like. "anchors" keeps an
element that a live insert names, as today. "place" is also searched without either, which allows more histories.

Run it with no argument for the rules, or with --deep for larger scopes. It exits 1 on an answer that is not
the expected one.
"""
import random
import sys
import time
from functools import cmp_to_key, lru_cache

HEAD = (0, 0)  # an id is (lamport, replica)
L, R = 0, 1


class Fugue:
    """An insert is (id, parent, side, right origin)."""

    @staticmethod
    def leave(op, rule):
        return {"today": (op[0], op[1]), "side": (op[0], op[1], op[2]), "place": op}[rule]

    @staticmethod
    def names(op):
        return (op[1], op[3])

    @staticmethod
    @lru_cache(maxsize=2_000_000)
    def order(inserts, compacted, rule):
        """Every element in the tree, in reading order, and the tree itself."""
        ops = list(inserts)
        gone = {}
        if rule == "place":
            ops += compacted
        else:
            gone = {c[0]: c for c in compacted}
        ops.sort()
        kids = {HEAD: ([], [])}
        up = {HEAD: None}
        side_of = {HEAD: R}
        ro_of = {HEAD: None}

        def present(i):
            side = None
            while i != HEAD and i not in kids:
                if i not in gone:
                    return HEAD, side
                side = gone[i][2] if rule == "side" else None
                i = gone[i][1]
            return i, side

        for i, parent, side, ro in ops:
            p, moved = present(parent)
            if moved is not None:
                side = moved
            kids[i] = ([], [])
            up[i], side_of[i] = p, side
            ro_of[i] = present(ro)[0] if ro is not None else None
            kids[p][side].append(i)

        def depth(n):
            d = 0
            while up[n] is not None:
                n = up[n]
                d += 1
            return d

        def less(a, b):
            da, db = depth(a), depth(b)
            x, y = a, b
            sa, sb = side_of[a], side_of[b]
            if da > db:
                for _ in range(da - db):
                    sa, x = side_of[x], up[x]
                if x == b:
                    return sa == L
            if db > da:
                for _ in range(db - da):
                    sb, y = side_of[y], up[y]
                if y == a:
                    return sb == R
            while up[x] != up[y]:
                x, y = up[x], up[y]
            if side_of[x] != side_of[y]:
                return side_of[x] == L
            if up[x] is None:
                return False
            s = kids[up[x]][side_of[x]]
            return s.index(x) < s.index(y)

        def ro_less(a, b):
            if a == b or a is None:
                return False
            return b is None or less(a, b)

        def cmp(a, b):
            if ro_less(ro_of[a], ro_of[b]):
                return 1
            if ro_less(ro_of[b], ro_of[a]):
                return -1
            return -1 if a > b else 1

        out = []

        def sort(n):
            kids[n][L].sort()
            kids[n][R][:] = sorted(kids[n][R], key=cmp_to_key(cmp))
            for c in kids[n][L] + kids[n][R]:
                sort(c)

        def walk(n):
            for c in kids[n][L]:
                walk(c)
            if n != HEAD:
                out.append(n)
            for c in kids[n][R]:
                walk(c)

        sort(HEAD)
        walk(HEAD)
        return tuple(out), kids

    @staticmethod
    def mint(i, left, order, kids):
        """The op insertAt sends for an element read just after [left]."""
        at = order.index(left) + 1 if left != HEAD else 0
        after = order[at] if at < len(order) else None
        if kids[left][R] or (left == HEAD and kids[HEAD][L]):
            return (i, after, L, None)
        return (i, left, R, after)


class Rga:
    """An insert is (id, after)."""

    @staticmethod
    def leave(op, rule):
        return op  # the predecessor is all that places it, and today's Compact has it

    @staticmethod
    def names(op):
        return (op[1],)

    @staticmethod
    @lru_cache(maxsize=2_000_000)
    def order(inserts, compacted, rule):
        ops = list(inserts)
        gone = {}
        if rule == "place":
            ops += compacted
        else:
            gone = dict(compacted)
        ops.sort()
        kids = {HEAD: []}
        for i, after in ops:
            while after != HEAD and after not in kids:
                after = gone.get(after, HEAD)
            kids[i] = []
            kids[after].append(i)
        out = []

        def walk(n):
            for c in sorted(kids[n], reverse=True):
                out.append(c)
                walk(c)

        walk(HEAD)
        return tuple(out), kids

    @staticmethod
    def mint(i, left, order, kids):
        return (i, left)


EMPTY = (frozenset(), frozenset(), frozenset())  # inserts, removed ids, what compacted elements left


def visible(kind, s, rule):
    order, _ = kind.order(s[0], s[2], rule)
    held = {op[0] for op in s[0]}
    return [i for i in order if i in held and i not in s[1]]


def merge(a, b):
    left = a[2] | b[2]
    gone = {c[0] for c in left}
    return (frozenset(o for o in a[0] | b[0] if o[0] not in gone), (a[1] | b[1]) - gone, left)


def clock(s):
    return max([o[0][0] for o in s[0]] + [c[0][0] for c in s[2]] + [0])


def steps(kind, rule, barrier, anchors, world, limits):
    """Every next world, each with the step that leads to it. A world is (replicas, inserts, removes)."""
    reps, ins, rem = world
    max_ins, max_rem = limits
    for r, s in enumerate(reps):
        seen = visible(kind, s, rule)

        def with_r(new, di=0, dr=0):
            return (reps[:r] + (new,) + reps[r + 1:], ins + di, rem + dr)

        if ins < max_ins:
            order, kids = kind.order(s[0], s[2], rule)
            for at in range(len(seen) + 1):
                i = (clock(s) + 1, r + 1)
                op = kind.mint(i, seen[at - 1] if at else HEAD, order, kids)
                yield (r, "insert at", at, op), with_r((s[0] | {op}, s[1], s[2]), di=1)
        if rem < max_rem:
            for i in seen:
                yield (r, "remove", i), with_r((s[0], s[1] | {i}, s[2]), dr=1)
        if rule != "none":
            can = [o for o in s[0] if o[0] in s[1]]
            if barrier:
                holds = lambda t, i: any(o[0] == i for o in t[0]) or any(c[0] == i for c in t[2])
                can = [o for o in can if all(holds(t, o[0]) for t in reps)]
            if anchors:
                named = {n for o in s[0] for n in kind.names(o)}
                can = [o for o in can if o[0] not in named]
            for o in sorted(can, key=lambda o: o[0]):  # one at a time; merges make every mixture of them
                yield (r, "compact", o[0]), with_r((s[0] - {o}, s[1] - {o[0]}, s[2] | {kind.leave(o, rule)}))
        for q, t in enumerate(reps):
            if q != r and t != s and (m := merge(s, t)) != s:
                yield (r, "merge from", q), with_r(m)


def pairs(kind, rule, world, known):
    """[known] with every pair this world reads, or None when one of them was read the other way."""
    new = set()
    for s in world[0]:
        v = visible(kind, s, rule)
        for a in range(len(v)):
            for b in range(a + 1, len(v)):
                if (v[b], v[a]) in known or (v[b], v[a]) in new:
                    return None
                if (v[a], v[b]) not in known:
                    new.add((v[a], v[b]))
    return known | new if new else known


def exhaustive(kind, rule, barrier, anchors, replicas, limits, depth):
    """Breadth first, so a history it returns is a shortest one."""
    start = ((EMPTY,) * replicas, 0, 0)
    layer = {(start, frozenset()): ()}
    seen = set(layer)
    for _ in range(depth):
        nxt = {}
        for (world, known), path in layer.items():
            for step, w in steps(kind, rule, barrier, anchors, world, limits):
                k = pairs(kind, rule, w, known)
                if k is None:
                    return len(seen), path + (step,), [visible(kind, s, rule) for s in world[0]], [visible(kind, s, rule) for s in w[0]]
                key = (w, k)
                if key not in seen:
                    seen.add(key)
                    nxt[key] = path + (step,)
        layer = nxt
        if not layer:
            break
    return len(seen), None, None, None


def walks(kind, rule, barrier, anchors, replicas, limits, depth, count, seed):
    """Long histories, chosen at random. Returns how many ran, how many failed, and how many compacted."""
    rnd = random.Random(seed)
    failed = compactions = 0
    for _ in range(count):
        world, known = ((EMPTY,) * replicas, 0, 0), frozenset()
        for _ in range(depth):
            options = list(steps(kind, rule, barrier, anchors, world, limits))
            if not options:
                break
            by = {}
            for o in options:
                by.setdefault(o[0][1], []).append(o)
            step, world = rnd.choice(by[rnd.choice(sorted(by))])
            compactions += step[1] == "compact"
            known = pairs(kind, rule, world, known)
            if known is None:
                failed += 1
                break
    return failed, compactions


def deep():
    """The proposed rule in larger scopes: about a minute and a half on one core."""
    ok = True
    for kind, replicas, limits, depth in ((Fugue, 2, (4, 2), 9), (Rga, 2, (4, 2), 9), (Fugue, 3, (4, 2), 8)):
        worlds, path, _, _ = exhaustive(kind, "place", False, False, replicas, limits, depth)
        ok &= path is None
        print(f"{kind.__name__:5} place {replicas} replicas, {limits[0]} inserts, {limits[1]} removes, {depth} steps: "
              f"{'none' if path is None else path} in {worlds} worlds", flush=True)
    return 0 if ok else 1


def main():
    if "--deep" in sys.argv:
        return deep()
    scale = 7
    rows = [  # kind, rule, barrier, anchors, must pass
        (Fugue, "none", True, True, True),
        (Fugue, "today", True, True, False),
        (Fugue, "side", True, True, False),
        (Fugue, "place", True, True, True),
        (Fugue, "place", False, False, True),
        (Rga, "none", True, True, True),
        (Rga, "today", True, True, False),
        (Rga, "place", False, False, True),
    ]
    ok = True
    for kind, rule, barrier, anchors, must in rows:
        t = time.time()
        worlds, path, before, after = exhaustive(kind, rule, barrier, anchors, 2, (4, 2), scale)
        failed, compactions = walks(kind, rule, barrier, anchors, 3, (9, 5), 30, 1500, 1)
        passed = path is None and failed == 0
        ok &= passed == must
        print(f"{kind.__name__:5} {rule:5} barrier={barrier!s:5} anchors={anchors!s:5} "
              f"exhaustive: {'none' if path is None else f'fails after {len(path)} steps'} in {worlds} worlds; "
              f"random: {failed} of 1500 fail, {compactions} compactions; "
              f"{'as expected' if passed == must else 'NOT AS EXPECTED'} ({time.time() - t:.0f}s)", flush=True)
        if path:
            for step in path:
                print("        ", *step)
            print("         read", before, "then", after)
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
