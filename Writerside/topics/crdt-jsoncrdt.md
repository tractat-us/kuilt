# JsonCrdt

Some friends plan a dinner in one shared list of venues. Ann changes a price on the train while Bob adds a venue in a
basement with no signal. When their phones meet, both changes are there, on both.

`JsonCrdt` is a JSON document that merges like that: objects, lists and plain values, inside each other up to 100 deep.

**Converges to:** the same document on every replica. What somebody wrote stays, unless a person who had seen it replaced or
removed it.

This page is about the document. Two more say what an app does with it:

- [Share a document between phones](crdt-jsoncrdt-sharing.md)
- [Keep a document across restarts](crdt-jsoncrdt-storing.md)

## Write by path

You open an `edit`, name the place, and say what goes there. A path is made of keys and of the ids of list elements:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdt -->
```kotlin
// Ann makes the list, and adds to its end. With null for `after`, a venue goes to the front.
var byAnn = JsonCrdt.empty().piece { it.edit(ann) { set(venues, JsonContent.List(venue("Café", 25))) } }
byAnn = byAnn.piece { it.edit(ann) { insert(venues, after = elements(venues).lastOrNull(), venue("Park", 0)) } }
var byBob = byAnn
```

- `set` replaces all that you saw at a place, and `remove` takes it away.
- `insert` adds an element to a list. It never changes places afterwards, and it keeps its `ElementId` when it is written.

**An index would point at another venue as soon as somebody adds one.** So hold on to the `ElementId`.

An `edit` is as good as one write or as many. Each write sees the ones before it, and so does what you read in the block. If the
block throws, nothing is written.

**Do not make two edits from one and the same document.** They count alike, so each deletes what the other wrote, and no error says
so. `doc.piece { it.edit(replica) { … } }` returns the document with the change in it: go on with that one.

## Read it

`content` is the whole document, `get` one place, and `elements` the ids of a list, in the order in which to show them.

**A plain value can be more than one**, after two people wrote it at the same time. So a value comes as a set of `candidates`, and your app says what to
show of them. All phones have them in the same order:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdtRead -->
```kotlin
// The text at a place. If two people wrote one at the same time, all phones take the same of the two.
fun JsonContent?.text(): String? =
    (this as? JsonContent.Value)?.candidates?.firstNotNullOfOrNull { (it as? JsonValue.Str)?.value }

// Ticked, if at least one of them ticked it.
fun JsonContent?.isTicked(): Boolean =
    (this as? JsonContent.Value)?.candidates.orEmpty().contains(JsonValue.Bool(true))

// Somebody ticked the bread while somebody else removed it, so it is there without its text.
val rows = doc.elements(items).map { id -> (doc[items / id / "text"].text() ?: "?") to doc[items / id / "done"].isTicked() }
```

## What travels

Every `edit` returns **the change alone**. A new price for one venue sends that price and the way to it, however long the list is:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdt -->
```kotlin
// Bob changes one price. Only that price travels, however long the list is.
val cafe = byBob.elements(venues).first()
val price = venues / cafe / "price"
val cheaper = byBob.edit(bob) { set(price, JsonContent.Value(20)) }
```

## Limits

- **There is no move.** Remove the element and insert it again. It is a new element then, with a new id. What somebody changes in the old one meanwhile stays at the old place.
- **An `ElementId` has no text form,** so you cannot send one in a message of your own.
- **Numbers are `Double`s.** Above 2<sup>53</sup> not every whole number exists. Write such a one as text.
- **At most 100 levels deep,** and a replica's id has at most 256 bytes. A write past that throws `IllegalArgumentException`.
- **A spot in a list can run full.** That takes hundreds of elements, each put right beside the last one. `insert` then throws `ListSpotFullException`. To
  go on, *one* device sets the whole list again. Let a person start it, because if two do it at once, every element is there twice.
- **Very many writes in one `edit` get slow.** 1,000 inserts into one list took 0.08 s on a laptop, and 5,000 took 2 s.

## When to use

`JsonCrdt` fits what people edit together and what has parts inside parts: a plan, a form, settings with sections. For a flat map
of values, [LWWMap](crdt-lwwmap.md) is lighter. For long text that several people type in, use [Fugue](crdt-fugue.md).

Many small documents that are shared together are best kept as **one**, with a top-level key for each.

## As tests

**Set and read a value:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="setThenGet" }

**Two people write different fields of one object:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="nestedObjectMerge" }

**A change beats a remove:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="addWinsOverConcurrentRemove" }
