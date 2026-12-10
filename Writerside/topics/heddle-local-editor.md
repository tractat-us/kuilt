# Letting an admin reshape the tree

The web team lead wants a bigger slice of the build farm, and would rather
not file a ticket for it. Your service has a settings page. She opens it,
drags a slider, reads "web's share starts again from level; nobody else
loses anything", and saves. The farm picks up the new tree while builds keep
running.

Heddle ships no such page, because every app brings its own screens. It
ships the model the page drives: load the running tree, edit it, check it,
say what saving would cost, preview the result, and save only if nobody else
saved first. This page walks that loop once, then opens each step.

> **Beta.** This engine is built and heavily tested, and its API can still change.

It assumes the engine from [Fair share in one program](heddle-local.md),
and the reload rules from
[Change the tree while builds run](heddle-local.md#change-the-tree-while-builds-run).
Every code block is quoted from a compiled sample, and every result it shows
is checked when the sample runs.

## The loop, once through

The page's whole state is two values: the tree it loaded, and the document
the admin is editing. Load the running tree and write it out as a document:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleMinimalEditor -->

```kotlin
// Load: the editor opens on the running tree, written out as a document. toDocument writes no
// appSettings, so an app that keeps any opens its stored document instead, and takes
// startedFrom from Topology.from of that document.
var startedFrom = heddle.topology
var document = startedFrom.toDocument()
```

The engine here runs two lanes, `heavy` and `light`. A **document** is the
tree as an admin would write it in a file: names, and weights as text such as
`"3"` or `"3/2"`. `Topology.from` reads one back, and the round trip is exact.

**Edit by path.** Each edit names a node by its path, a list of child
indices from the root, and answers either the new document or a refusal
naming the node to blame:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleMinimalEditor -->

```kotlin
// Edit by path. Renaming light to its sibling's name is refused, and the page marks that sibling.
val clash = document.rename(listOf(1), "heavy")
check(clash is TopologyEdit.DuplicateName && clash.path == listOf(0))
document = (document.rename(listOf(1), "interactive") as TopologyEdit.Edited).document
document = (document.addChild(emptyList(), TopologyDocument.Lane("batch", weight = "0")) as TopologyEdit.Edited).document
```

**Check it.** An edit checks only the shape of the tree. A weight of `0` goes
in as a file would put it, and `Topology.from` reports it, with the path to
fix:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleMinimalEditor -->

```kotlin
// Validate. A problem's path is the path to edit, so the page fixes the weight where it points.
val problem = (Topology.from(document) as TopologyParse.Invalid).problems.single()
check(problem.path == listOf(2) && problem.kind == TopologyProblem.Kind.INVALID_WEIGHT)
document = (document.setWeight(problem.path, "1") as TopologyEdit.Edited).document
val candidate = (Topology.from(document) as TopologyParse.Valid).topology
```

**Say what saving costs.** Compare the candidate with the tree the page
loaded, never with the previous edit. Each change says whether it costs a
group its fairness history:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleMinimalEditor -->

```kotlin
// List what the save changes against the tree the editor loaded. A new tree is refused, not
// saved; the changes that lose history are the warning, and here the rename drains light.
val changes = startedFrom.changesTo(candidate)
check(changes.none { it.saveEffect == TopologyChange.SaveEffect.NEW_TREE })
val warnings = changes.filter { it.saveEffect == TopologyChange.SaveEffect.LOST }
check(warnings.single().names == listOf("pool", "light"))
```

The rename is the warning. Heddle knows a group by its name and its place, so
a renamed `light` is a new lane with no history, and the old one drains away.
The page should say so in words before the admin confirms.

**Preview, then save.** The preview works the save out on a copy and changes
nothing. The save passes the tree the page loaded, so it lands only if that
tree is still the one running:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleMinimalEditor -->

```kotlin
// Preview what the save would do to the running engine, checked against the same tree.
val preview = heddle.previewApply(candidate, generation = 2L, startedFrom = startedFrom)
check(preview is PreviewOutcome.Previewed && preview.preview.result.refusals.isEmpty())

// Meanwhile another admin saves a new weight for heavy.
val theirs = Topology("pool", listOf(Topology.Lane("heavy", Weight.of(3)), Topology.Lane("light")))
val theirSave = heddle.apply(theirs, generation = 1L, startedFrom = startedFrom)
check(theirSave is ApplyOutcome.Applied && theirSave.result.refusals.isEmpty())

// Checked apply. Saved as it stands, the edit would undo theirs, so it is refused and changes nothing.
val refused = heddle.apply(candidate, generation = 2L, startedFrom = startedFrom)
check(refused is ApplyOutcome.TreeChanged && refused.current == theirs)
```

Another admin saved first. Saved as it stands, this edit would quietly undo
their new weight, so the save answers `TreeChanged` with the tree that is
running now, and changes nothing. The page reloads from that tree, the admin
makes the edit again, and the save keeps both:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/LocalHeddleSamples.kt#sampleMinimalEditor -->

```kotlin
// So the page reloads from the running tree, the admin makes the edit again, and the save keeps theirs.
// An app that keeps appSettings reloads the document the other admin stored, as it loaded.
startedFrom = refused.current
document = (startedFrom.toDocument().rename(listOf(1), "interactive") as TopologyEdit.Edited).document
document = (document.addChild(emptyList(), TopologyDocument.Lane("batch")) as TopologyEdit.Edited).document
val redone = (Topology.from(document) as TopologyParse.Valid).topology
check(startedFrom.changesTo(redone).none { it is TopologyChange.WeightChanged })
check(heddle.previewApply(redone, generation = 2L, startedFrom = startedFrom) is PreviewOutcome.Previewed)
val saved = heddle.apply(redone, generation = 2L, startedFrom = startedFrom)
check(saved is ApplyOutcome.Applied && saved.result.refusals.isEmpty())
```

That is the loop. A page that stops reading here has everything it needs.
The sections below open each step.

## Edits by path

The edits on a `TopologyDocument` are `setWeight`, `setMaxConcurrent`,
`addChild`, `remove`, `rename`, `move`, `setTemplate`, `setAppSettings`,
`laneToGroup` and `groupToLane`. None throws, and the document it was asked of is left as it was.

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/TopologySamples.kt#sampleTopologyDocumentEdits -->

```kotlin
var document = running.toDocument()

// A path is child indices, as on a TopologyProblem: [0, 1] is acme's batch lane.
val reweighted = document.setWeight(listOf(0, 1), "2")
check(reweighted is TopologyEdit.Edited && reweighted.history == TopologyEdit.History.SHARE_RESTARTS)
document = reweighted.document

// history is what one edit does: a rename replaces hobby, and so does renaming it back.
val renamed = document.rename(listOf(1), "hobbyists")
check(renamed is TopologyEdit.Edited && renamed.history == TopologyEdit.History.REPLACED)
val back = renamed.document.rename(listOf(1), "hobby")
check(back is TopologyEdit.Edited && back.history == TopologyEdit.History.REPLACED)
document = back.document

// A template lets the app attach children to hobby while it runs, here two levels deep.
// Adding one costs nobody history; removing it later would drain the attached children.
val attaching = document.setTemplate(listOf(1), TopologyDocument.ChildTemplate("2", template = TopologyDocument.ChildTemplate()))
check(attaching is TopologyEdit.Edited && attaching.history == TopologyEdit.History.KEPT)
document = attaching.document

// An edit that would give two siblings one name is refused, naming the sibling that has it.
val refused = document.addChild(listOf(0), TopologyDocument.Lane("batch"))
check(refused == TopologyEdit.DuplicateName(listOf(0, 1), "batch"))

// Dragging interactive below batch reorders acme's children, which costs nobody history.
// The index counts them with interactive taken out, so 1 is the end.
val dragged = document.move(listOf(0, 0), parent = listOf(0), index = 1)
check(dragged is TopologyEdit.Edited && dragged.path == listOf(0, 1) && dragged.history == TopologyEdit.History.KEPT)
```

- **A path is the address a problem comes back with.** A `TopologyProblem`
  and a `TopologyChange` carry the same child-index path, so the page can
  jump from a complaint straight to the field to fix. Two siblings with one
  name still have an address each.
- **An index is a place, not a node.** `remove` and `move` shift later
  siblings up one, and `Edited.path` says where the edit landed. `addChild`
  and `move(path, parent)` append. `move(path, parent, index)` puts the node
  at `index` among its new siblings, as a tree widget does when an admin drags
  a row. Within one parent the index counts the siblings with the moved node
  taken out.
- **`Edited.history` is what this one edit does.** `REPLACED` for a rename,
  or a move to another parent; `DRAINS` for a removal; `SHARE_RESTARTS` for a
  new weight; `STARTS_EMPTY` for a new child; `KEPT` for a ceiling, a reorder,
  a change of kind or an edit that changes nothing; `NEW_TREE` for a renamed root. Edits do not
  cancel each other out here, which is why the warning before saving comes
  from comparing whole trees, below.
- **`setTemplate` replaces a group's whole template**, nested levels
  included, so change one field with `template.copy(...)`. Passing `null`
  removes the template. Its `history` is what happens to the children the app
  attached under it.
- **`laneToGroup` and `groupToLane` change a node's kind** and keep its name,
  weight, ceiling, settings and history. The new group is empty until
  `addChild` or `setTemplate` fills it. `groupToLane` takes only an empty
  group, so its children and template go by edits that say what they cost.
- **The refusals** are `NoSuchNode`, `NotAGroup`, `NotALane`, `NotEmpty`,
  `DuplicateName`, `AtRoot` (the root has no weight, ceiling, template or
  parent) and `IntoItself` (a move under its own subtree). Each names a path to mark on the page.

## What a save costs

`startedFrom.changesTo(candidate)` lists the changes in document order, each
addressed like a problem: child indices from the root, and the names along
them. A renamed node shows up as a `Removed` and an `Added`, because there is
no such thing as a move that keeps history. Each change carries a
`saveEffect`, so the page warns and refuses without sorting the kinds itself:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/TopologySamples.kt#sampleTopologyChangeHistory -->

```kotlin
val changes = running.changesTo(edited)
check(changes.none { it.saveEffect == TopologyChange.SaveEffect.NEW_TREE })
// Of four changes, only the removal of batch costs anyone their history.
val warnings = changes.filter { it.saveEffect == TopologyChange.SaveEffect.LOST }
check(changes.size == 4 && warnings.map { it.names } == listOf(listOf("pool", "acme", "batch")))

// A renamed root is a new tree, which apply throws on, so the save is refused, not warned about.
val renamed = draft("farm") { lane("batch") }
check(running.changesTo(renamed).first().saveEffect == TopologyChange.SaveEffect.NEW_TREE)
```

| Change | `saveEffect` | What the admin should hear |
|---|---|---|
| `Added` | `KEPT` | A new group starts level with its siblings. |
| `Removed` | `LOST` | It closes now and retires when its running work ends. |
| `WeightChanged` | `LOST` | Its share starts again from level: neither owed nor charged for its past. |
| `CeilingChanged` | `KEPT` | Only how many may run at once changes. |
| `LaneBecameGroup`, `GroupBecameLane` | `KEPT` | |
| `TemplateAdded` | `KEPT` | The app can now attach children here. |
| `TemplateRemoved` | `LOST` | Every attached child closes for good. |
| `TemplateChanged` | `LOST` with a new weight or a level removed, else `KEPT` | |
| `RootRenamed` | `NEW_TREE` | Not an edit: `apply` throws on it, so refuse the save. |

A change is defined only between valid trees, so check each document with
`Topology.from` first. Reordering siblings is not a change, since nothing in
Heddle reads the order. One change is one cause: a lane whose weight and
ceiling both changed is a `WeightChanged` and a `CeilingChanged`.

## Previewing, and saving only if nothing moved

`previewApply(candidate, generation, startedFrom)` works the save out on a
copy. Its `preview.result` is exactly the `ApplyResult` the save would return:
which removals would wait on running work, and which changes the engine would
refuse. Its `preview.after` is a view of the engine straight after, to ask who
goes next and what each group is owed. A page with only a stored snapshot asks
`LocalHeddleSnapshot.previewApply(policy, …)` the same way.
[Showing who goes next](heddle-local-preview.md) and
[Is it fair right now?](heddle-local-shares.md) cover what to ask the view.

Four rules keep the preview honest:

- **Preview and save with the same `generation`.** It names the parts a save
  adds, so a different one gives them different ids.
- **The check compares trees, not activity.** Leases, charges, `attach` and
  `detach` leave the tree as it is, so a busy engine never refuses a save. The
  engine's `revision`, which moves on every lease, answers a different
  question: whether the preview's numbers are still current.
- **The tree is compared as written.** A save that only reordered siblings is
  refused too, though `changesTo` lists nothing for it.
- **A refused save changed nothing.** Do not retry it blind. List the changes
  again from `TreeChanged.current`, and save once the admin has seen them.

Whether a save lands at once is a separate matter.
[Change the tree while builds run](heddle-local.md#change-the-tree-while-builds-run)
covers removals that wait for running work, and changes the engine refuses.

## Your own settings on each node

A host often keeps something of its own on each part of the tree: the rule
that routes a build to a lane, or the key a team's children are split by.
Every group, lane and template in a document has `appSettings`, a map of
text Heddle keeps beside the node and never reads:

<!-- verbatim from kuilt-heddle-core/src/commonSamples/kotlin/us/tractat/kuilt/heddle/TopologySamples.kt#sampleAppSettings -->

```kotlin
// A move takes main's match rule along, and a new rule is one more edit that costs no history.
val moved = stored.move(listOf(0, 0), listOf(1), 0)
check(moved is TopologyEdit.Edited)
val ruled = moved.document.setAppSettings(listOf(1, 1), mapOf("match" to "cron"))
check(ruled is TopologyEdit.Edited && ruled.history == TopologyEdit.History.KEPT)
val edited = ruled.document
check((edited.children[1] as TopologyDocument.Group).children[0] == TopologyDocument.Lane("main", appSettings = mapOf("match" to "branch:main")))
```

The settings follow their node through every move and rename, so the host
needs no side table keyed by paths that shift. `appSettingsChangesTo` lists
what an edit did to them, one change per key.

One catch: the running tree does not hold them. `Topology.from` ignores them
and `toDocument()` writes none, so an app that uses them stores its document
and opens the editor on that, not on `heddle.topology`. It keeps `startedFrom`
as `Topology.from` of the stored document. Report your own checks on the
settings as problems of kind `CONSUMER`, so they reach the page the same way.

## Going further

The [agent cookbook's editor sections](https://github.com/tractat-us/kuilt/blob/main/docs/agent-cookbook/heddle.md#a-minimal-editor-end-to-end)
cover the rest: every refusal, each arm of a change, and the settings report in
document order. The API reference has each type in full.
