# JsonCrdt

Some friends plan a dinner in one shared list of venues. Ann changes a price on the train while Bob adds a venue in a
basement with no signal. When their phones meet, both changes are there, on both.

`JsonCrdt` is a JSON document that merges like that: objects, lists and plain values, inside each other up to 100 deep.

**Converges to:** the same document on every replica. What somebody wrote stays, unless a person who had seen it replaced or
removed it.

## Write by path

You open an `edit`, name the place, and say what goes there. All that you write in one `edit` arrives as one change. A path is made of keys and of the ids of list elements:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdt -->
```kotlin
// Ann makes the list, and adds to its end. With null for `after`, a venue goes to the front.
var byAnn = JsonCrdt.empty().piece { it.edit(ann) { set(venues, JsonContent.List(venue("Café", 25))) } }
byAnn = byAnn.piece { it.edit(ann) { insert(venues, after = elements(venues).lastOrNull(), venue("Park", 0)) } }
var byBob = byAnn
```

- `set` replaces all that you saw at a place, and `remove` takes it away.
- `insert` adds an element to a list. It never changes places afterwards, and it keeps its `ElementId` when it is written.
- `content` reads the whole document, `get` one place, and `elements` the ids of a list.

**An index would point at another venue as soon as somebody adds one.** So hold on to the `ElementId`.

## What travels

Every `edit` returns **the change alone**. A new price for one venue sends that price and the way to it, however long the list is:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdt -->
```kotlin
// Bob changes one price. Only that price travels, however long the list is.
val cafe = byBob.elements(venues).first()
val price = venues / cafe / "price"
val cheaper = byBob.edit(bob) { set(price, JsonContent.Value(20)) }
```

Hand it to a replicator with `quilter.mutate { it.edit(replica) { set(path, content) } }`. Without one,
`doc.piece { it.edit(replica) { … } }` gives you the document with the change in it.

## When two people write at once

**Two values at one place are both kept.** A reader gets both, and the next write settles it:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdt -->
```kotlin
// Both change it at once. Neither had seen the other's price, so both are there.
val annsPrice = byAnn.edit(ann) { set(price, JsonContent.Value(22)) }
val bobsPrice = byBob.edit(bob) { set(price, JsonContent.Value(18)) }
byAnn = byAnn.piece(annsPrice).piece(bobsPrice)
byBob = byBob.piece(bobsPrice).piece(annsPrice)
check(byAnn == byBob)
check((byAnn[price] as JsonContent.Value).candidates == setOf(JsonValue.Num(22.0), JsonValue.Num(18.0)))
```

**A change beats a remove, and only the change comes back.** Ann removes a venue while Bob sets its price. The venue is there
again, with a price and no name. If your app wants all or nothing, write the whole venue.

**A tap can come too late.** Somebody removes the venue after the user saw it, and before their tap arrives. Then `set` throws
`ElementGoneException`, so expect it and tell the user. The same happens if somebody wrote an object in place of the whole list.
`remove` does nothing in that case. An `insert` *after* the venue still knows where it stood, and one into a list *inside* it throws.

More of each, as tests:

**Set and read a value:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="setThenGet" }

**Two people write different fields of one object:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="nestedObjectMerge" }

**A change beats a remove:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="addWinsOverConcurrentRemove" }

**Two values at one place, and one more write that settles it:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="concurrentScalarWritesProduceMultiValue" }

## When to use

`JsonCrdt` fits what people edit together and what has parts inside parts: a plan, a form, settings with sections. For a flat map
of values, [LWWMap](crdt-lwwmap.md) is lighter. For long text that several people type in, use [Fugue](crdt-fugue.md).

An older kuilt wrote documents in another format. Such a document is refused, with an error that says so. To keep one, write it out as plain
JSON with the build that wrote it, and have one device write that into a new document.
