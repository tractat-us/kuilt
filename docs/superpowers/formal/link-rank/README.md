# Which of two links is kept, and does the pair get back together?

Two peers can have two links for a while: both dialled, or one end dialled again because its link was dead. Both ends
have to keep the same one, and it must not be the dead one. This TLA+ model compares four rules for that (#4572). It chose the one that
[`link-layer.md`](../../../architecture/link-layer.md#current-design) describes and `LinkRank` implements.

## The rules

Each end says something on a link as it opens, and both rank the link by what the two said. The higher count wins, and at a tie the
smaller nonce does.

| Rule | What an end says | The count of the link |
|---|---|---|
| `sum` | how often it has let a peer go | the two, added. Protocol 23 to 29. |
| `past` | the same, and a redial counts past the link it doubts | the same |
| `later`, **A** | a count for this peer, which a drop or a redial moves past the old link | the later of the two |
| `fresh`, **B**, the rule | the number of the link it has or lost last, and whether it has none that it trusts | the later of the two, and one more if either end trusts none |
| `newest`, a control | as `fresh` | as `fresh`, but an end keeps the link that it opened last |

## What is asked

- **`NeverBeaten`.** An end that has no link, or doubts the one it has, dials. That dial never loses to a dead link that an end already had when the dial began.
- **`Agree`.** Once nothing is under way, both ends are on the same link or on none.
- **`SameChoice`.** Once both ends have seen every open link, they have not chosen differently. Each would close the other's.
- **`Small`.** No number is higher than the number of dials so far. `past` is known to break it: with redials from alternating ends its count
  grows like the Fibonacci numbers, and is at the top of 64 bits after 90. That was worked out by hand.

## What came out

| Rule | Scope | `NeverBeaten` | `Agree` | States |
|---|---|---|---|---|
| `sum`, `past`, A | links die | **violated** | holds for A | |
| **B** | links die | holds | holds, and `SameChoice` too | 13,195,916 |
| **B** | an end may also start again, get a new seam, or forget the other | holds | holds | 21,666,790 |
| **B** | the same with three redials | holds | holds | 26,351,714 |
| **B** | the same with two faults and one redial | holds | holds | 152,769,422 |

`expected.txt` has every row, and `expected-long.txt` the last two. Random runs with five links, four faults and three redials looked at more than
100 million states each and found nothing either.

**Why A is not enough.** Nobody has started again or forgotten anything:

1. `a` dials link 1. It opens at `a`, and not yet at `b`.
2. `b` has no link, so it dials link 2.
3. Link 1 dies. `b` never had it, so it has no drop to count.
4. Both links have the same count at `a`, and the nonce may keep link 1, which is dead.

Under B, `b` says on link 2 that it has no link, and `a` says the number of link 1. So link 2 is one higher.

## What one more dial is left for

Two cases are outside `NeverBeaten`, or break it. Each costs one dial, and the next one wins.

- **Two links are opening at the same moment, and one of them dies or is given up.** An end that has both half open has said on neither that it has
  the other. They have the same number, and the nonce may keep the wrong one. `fresh small SameChoice` is an end that gives up a dial and dials again. If the
  end loses a link while the next one opens, `Mesh.addLink` mostly answers `Stale`.
- **An end forgets the other while a link to it is opening** (`fresh forgets`). A mesh remembers the last link that it lost to each of 1,024 peers. If one falls out in
  just that moment, a link that ties with the lost one is let in at one end and loses at the other.

**`freshLoom wide`** shows that the number has to come from the links. If an end keeps a number of its own beside them, which a new seam goes on from, a dial can lose again.

**When the number is read** makes no difference to the two properties: as `Open` is written, which is what the code does, or as the dial begins (`freshEarly`).

## Running it

```bash
gh release download v1.7.4 -R tlaplus/tlaplus -p tla2tools.jar -D "$SCRATCH"
shasum -a 256 "$SCRATCH/tla2tools.jar"
# 936a262061c914694dfd669a543be24573c45d5aa0ff20a8b96b23d01e050e88

export TLA2TOOLS=$SCRATCH/tla2tools.jar OUT=$SCRATCH/tlc JAVA_HOME=<a JDK 11 or later>
docs/superpowers/formal/link-rank/run-tlc.sh later deaths NeverBeaten
docs/superpowers/formal/link-rank/run-tlc.sh --matrix
LIMIT=7200 HEAP=8g WORKERS=6 JOBS=1 docs/superpowers/formal/link-rank/run-tlc.sh --matrix expected-long.txt
```

The matrix takes about 5 minutes, and the long one about half an hour. Neither Gradle nor CI runs them, as with the other TLA+ models here. A `VIOLATED` run
leaves its trace in the log under `OUT`.

## What it leaves out

- **More than three links** in an exhaustive run, and more than two faults. `holds` means none within the scope, and is not a proof.
- **A far end that lies.** It can name the highest number there is, and then only that id's links tie, for as long as its link lives. Once that is lost,
  the code says 0 in place of such a number, so the next links count up again. `LinkRankTest`, `MeshLinkGreetingTest.nobodyCanKeepAPeerOutWithTheHighestNumber`
  and `MeshAddedLinkTest.aNumberThatNoHonestEndNamesGoesWithItsLink` cover that. In the model the numbers have no top.
- **What is on the links.** That no frame is lost or repeated when one link replaces another is `MeshConformanceSuite`'s, and so is their order. Links that
  open at one moment are the one exception to that ([`link-layer.md`](../../../architecture/link-layer.md)).
- **A third peer.** What an end says concerns one peer, so another cannot change it, except by pushing it out of the 1,024.
- **Time.** An end finds a dead link at some moment. How long that takes, and the back-off after a stall, are not here.

## From model to code

| In the model | In the code |
|---|---|
| `Count(l)`, `Beats` | `LinkRank` |
| `Known(p)`, `fresh`, and the time of `Write` | `MeshSeam.standingWith`, called as `Open` is written |
| `lost[p]` | `MeshSeam.lastLost` |
| `stale`, with `before` | `MeshSeam.refusalOf` |
| `Dial` over a link that is doubted | `Mesh.addLink` with `redialOf` |
| the trace of A | `MeshAddedLinkTest.aPeerThatNeverHadTheFirstLinkWinsWithItsOwnDial` |
