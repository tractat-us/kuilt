# How the dinner workspace merges

Two friends are planning dinner on two phones. On the train, one of them deletes a
restaurant from the shortlist. At the same moment, in a basement with no signal, the other
changes that restaurant's price. When the phones meet again, what should the list say? Is
the restaurant gone, back, or listed twice? Nobody is wrong, and nobody is in charge, so the
app needs a rule it can apply the same way on both phones, whichever message arrives first.

This page records the rule each candidate design actually produced, and which design the
next prototype (M2) builds on. Every result below comes from a test that ran the merge. Source
lines appear only to explain a pinned result, never to supply one.

## The short answer

Build M2 on the **typed single-log model**: one shared log of small typed entries ("venue
added", "price set", "venue removed", "budget set"). It gives every input an identity of its own, which
others can cite, and it keeps every input, also those that lost. The JSON-document model keeps a restaurant's
identity through every edit too, and sends less for each one (67 B against 135 B on a three-venue list). But it
holds only the current state, and exposes no dot for what anybody wrote. The full recommendation, with its costs, is at the end.

> **The JSON results are of the `JsonCrdt` that replaced the first one (#3126).** The probe was first run on that first one, where an
> edited restaurant became a new one, two prices at once made two restaurants, and each edit sent the whole list. None of that
> happens any more. The choice of M2 rested on those results too. It stands on the Identity row alone now.

## The two candidates

Both are pure values that merge with `piece`. There is no network here; replication is
`Quilter`'s job and has its own tests.

- **Typed** (`TypedModel`) is one `Rga<Entry>` log. Every change appends an entry, so every
  change is an `Rga` element and carries a `Dot`, the library's unit of identity. A removal is
  itself an appended entry. The model reads the log to work out the current list.
- **JSON** (`JsonModel`) is one `JsonCrdt` document,
  `{"shortlist": [{name, price}], "budget": 30}`. A restaurant is an element of the `shortlist`, and every
  write goes by path, so a price is set in place.

A restaurant's **handle** names it for as long as it is there: the `Dot` of the entry that added it in the typed model, and the `ElementId`
of the list element in the JSON model. The app holds handles, never list indexes, because an index shifts under a concurrent change.

The ruling on #2869 is that identities come from dot-carrying types only. The last column of
the table asks whether each result honours that identity requirement. The ruling's other half,
what happens once old history is garbage-collected, is not tested here; see the end.

## The decision table

Every probe starts from three restaurants added on replica `a` (Uno 40, Due 25, Tre 30),
forks into `x` on `a` and `y` on `b`, and merges both ways. `MergeProbe.bothOrders` asserts
that `x.piece(y)` and `y.piece(x)` give the same shortlist, budget and budget candidates, for
every probe and both models. The model tests are `TypedModelProbeTest` (typed) and
`JsonModelProbeTest` (JSON); test names below are methods on those classes unless another
class is named.

| Question | Typed result | JSON result | Pinned by | Fits the dot-only ruling? |
|---|---|---|---|---|
| **Identity.** Does every input carry a dot? | Yes. The venue and the budget write each add a dot. | No. The document names every change and keeps those names to itself. A venue has an id that stays, but no write can be cited. | `IdentityTest.typedModelGivesEveryInputADot`, `IdentityTest.jsonModelExposesNoDots` | Typed yes. JSON **no**. |
| **Identity across logs.** Can two `Rga` logs, joined in a `LatticeProduct`, supply the identities? | Ruled out. A replica's first insert into each log is `Dot(a, 1)` in both, so the product holds one dot for two inputs. Hence one log. | Not applicable. | `TwoLogProductTest.twoRgaLogsMintTheSameDot` | A dot is unique **within one log**, not across a workspace. Only a single log fits. |
| **P1 — edit through a handle while another venue is added.** | Due shows 22 and its handle still reaches it. Rows `Uno@40, Due@22, Tre@30, Zero@10`. | The same. | `listIdentityEditLandsOnDue` in both classes | Typed yes. JSON keeps the venue's identity, but the edit has none. |
| *P1 caveat* | `addVenue` only appends, so P1 never puts a venue *ahead* of Due and cannot tell a handle from an index. The typed test pins that Due stayed at index 1. P1b is the arm that shifts the index. | | `TypedModelProbeTest.listIdentityEditLandsOnDue` (index precondition) | — |
| **P1b — edit through a handle while the venue ahead is removed.** Due moves from index 1 to 0. | Due at 22 at index 0, still reached by its handle. Rows `Due@22, Tre@30`. A later action on `b` through the same handle lands on Due. | The same. | `listIdentityHoldsWhenTheVenueAheadIsRemoved` and `actionThroughHandleAfterShiftLandsOnDue` in both classes | As P1. |
| **P2 — two concurrent prices on one venue** (Uno: `a` 35, `b` 45). | One Uno, at 45. Both `PriceSet`s get Lamport 4 and both stay in the log; `(4, b)` beats `(4, a)`. The shortlist shows no trace of the loser. | One Uno. The document has both prices until somebody writes again. The model shows the higher, 45. | `concurrentFieldEditKeepsOneVenueAtTheGreaterRgaIdPrice`, `TypedModelOrderTest.concurrentPriceSetsGoToTheGreatestRgaIdInBothMergeOrders`; `concurrentFieldEditKeepsOneVenueWithBothPrices` | Typed yes. JSON keeps one venue, and no dot for either price. |
| **P3 — delete versus a concurrent price edit** (`a` removes Tre, `b` sets it to 28). | **Remove wins.** The shortlist hides Tre whatever its edits. Rows `Uno@40, Due@25`. | **Only the price is left.** Tre comes back as `{price: 28}`, without a name. The model hides a venue without a name, so the rows are the same. | `deleteVersusEditRemoveWins`; `deleteVersusEditLeavesAPriceWithoutAName` | Typed yes: one defined outcome in both orders. JSON: defined too, and the venue keeps its id. |
| **P4 — two concurrent budgets** (`a` 30, `b` 50). | Effective budget 50, by greatest `RgaId`. Candidates `[50, 30]`, winner first, so the loser stays visible. | Effective budget `null`: no winner. Candidates `[30, 50]`. Both values are recoverable, so the conflict is visible. | `concurrentBudgetPicksTheGreaterRgaIdAndKeepsTheLoser`, `TypedModelOrderTest.concurrentBudgetsGoToTheGreatestRgaIdInBothMergeOrders`; `concurrentBudgetHasNoWinnerAndKeepsBoth` | Typed yes. JSON keeps the conflict visible but the budget has no dot (Identity row), so no. |
| **Typed ordering trap.** Is "last in the log" the last writer? | **No.** `Rga.entries()` walks concurrent siblings in *descending* id order, so "last in `entries()`" picks the lower id. The model sorts by `RgaId` explicitly. | Not applicable. | `TypedModelOrderTest` (both tests pin the raw `entries()` order as a precondition) | Fits, but only because the model sorts; see Missing canonical APIs. |
| **P5 — bytes on the wire for one price edit** on a 3-venue list (JVM CBOR), and at 1, 10 and 30 venues. | 135 B: one inserted entry. 135 B at 1 and at 10 venues, 139 B at 30. The delta never carries the list; only its two ids' integers widen as the log's history grows (a byte per field past 23 entries, and history counts every edit, not just venues). | 67 B when the author of the venues edits, and 68 B when another does. 64 B at 1 venue, 71 B at 10 and at 30. The delta never carries the list either. | `fieldEditDeltaIs135Bytes`, `fieldEditDeltaCarriesOnlyItsIdsWidening`; `fieldEditDeltaCarriesNoOtherVenue` | Size is not a ruling question; it matters for the M4 phone. |

The numbers are JVM-only. No claim is made for other targets.

## Unsupported shapes

Each is a shape a caller might reach for, with what they would actually get.

- **A price for a restaurant that somebody removed (JSON).** The write throws `ElementGoneException`, and removing it again does
  nothing (`aPriceForARemovedVenueIsRefused`). An app has to expect this, since the removal can arrive just before a tap.
- **A dot for what was written in the JSON document.** There is none (`IdentityTest.jsonModelExposesNoDots`). Nothing throws. A
  caller that needs an identity to cite gets an empty `causalDots()` and no error, so it must
  refuse at its own boundary.
- **Identity across two `Rga` logs.** Two logs mint colliding dots
  (`TwoLogProductTest.twoRgaLogsMintTheSameDot`). Nothing throws; the product silently holds
  fewer dots than inputs.

The typed model has no `SHAPE:` line. It refuses a handle that is not on the local shortlist
(`requireVisible`), but no test pins that refusal.

## What the library is missing, and what the app decides

### Missing canonical APIs

1. **An in-place update of a list element that keeps its identity.** `JsonCrdt` has it now (#3126). `Rga` does not, and the typed
   model does not need it, because it never edits an element; it appends.
2. **"Last writer wins by `RgaId`" over an `Rga` log, as a reusable primitive.** Confirmed. The
   obvious reading, "last in `entries()`", is wrong for concurrent writes
   (`TypedModelOrderTest`), and every consumer of a single log will hit it. The typed model
   hand-rolls the sort today.
3. **A per-op causal context (a version vector on each insert).** Confirmed, but not blocking.
   "Which concurrent writes did the effective value beat" needs to know what each author had
   seen. The `Rga` records only one predecessor, so `TypedModel.budgetCandidates` walks the
   `after` chain plus the author's own earlier inserts. That is an over-approximation: it
   never drops a concurrent budget, but it can keep one the author had in fact seen. This rests
   on the model's `NEEDS:` line; the P4 tests pin the concurrent case, and **no test exercises
   the over-approximating case**.
4. **A dot for each write in a `JsonCrdt`, which others can cite.** Confirmed. The document has such names inside and shows
   none. The recommended model does not use `JsonCrdt`.
5. **A workspace-wide dot space across several `Rga` logs.** Rejected for M2. The single log
   sidesteps it (`TwoLogProductTest`). It becomes a real need only if the state is ever split
   into several logs.

Items 2 and 3 are needed for the app's **reads** of the typed log (which price wins, which
budgets are still in conflict), not for identity. Identity needs neither.

### Application policy

These are choices the app makes on top of the typed log. The tests pin today's choice; none is
the library's to make.

- **Delete versus edit: remove wins** (P3). The typed model appends every change and deletes
  nothing (its class KDoc; P3 does not assert the edit's entry survives), so the app could
  surface it ("Tre was removed; Sam had changed its price") without changing the merge.
- **Concurrent prices: greatest `RgaId` wins** (P2). The loser stays in the log
  (`concurrentFieldEditKeepsOneVenueAtTheGreaterRgaIdPrice`) but the shortlist shows no trace
  of it. Showing the loser is a policy the app can add, the same way the budget does.
- **Concurrent budgets: pick one, keep the rest visible** (P4). The typed model answers 50 and
  lists `[50, 30]`; "ask a person" is the app acting when that list has more than one value.
  JSON's `null` is the opposite policy, "no answer until someone decides", and is equally
  visible.
- **Entry encoding.** Short `@SerialName` discriminators keep the class name off the wire, and
  are part of why P5's typed edit is 135 B.

## Recommendation

M2 adopts the **typed single-log model**, one `Rga<Entry>` log. The deciding row is
Identity: every input has a dot, and nothing that is written in the JSON document has one to show. The log also keeps every input
that lost, where the document keeps only the current state. It fits the
ruling's identity requirement (Identity row) without a new primitive. The cost is that the app,
not the library, owns the reading of the log. It must sort for last-writer-wins by `RgaId`,
because sequence order is not id order (`TypedModelOrderTest`). It must choose remove-wins and
its conflict display. And it must accept that `budgetCandidates` over-approximates concurrency
until the `Rga` carries a per-op causal context.

An app that has no need to cite an input, and wants only to share the list, is better off with the JSON model: half the
bytes, half the code, and no log that grows.

### Not tested here: garbage collection

**Everything in this subsection is untested by this probe, and is reasoning from the model's
shape and the library's source.** The ruling also asks that garbage-collected reports degrade
to a readable basis rather than to "unknown", and the epic asks that identities survive
deletion, compaction and restart. This probe covers none of that.

- The typed log never tombstones: a removal is an appended `Removed` entry. So `Rga.compact`,
  which reclaims removed elements, has nothing to reclaim, and only `Rga.dropWindow` can bound
  the log.
- A window is not neutral for this model. One that drops a `Removed` entry but keeps its
  `VenueAdded` would bring the venue back. One that drops a `VenueAdded` would orphan its
  `PriceSet`s.
- How the model should read a windowed log is open. The causality track inherits exactly this
  question when it adopts the model.
