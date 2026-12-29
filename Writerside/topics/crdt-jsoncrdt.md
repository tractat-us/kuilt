# JsonCrdt

Some friends plan a dinner in one shared list of venues. Ann changes a price on the train while Bob adds a venue in a
basement with no signal. When their phones meet, both changes are there, on both.

`JsonCrdt` is a JSON document that merges like that: objects, lists and plain values, inside each other up to 100 deep.

**Converges to:** the same document on every replica. What somebody wrote stays, unless a person who had seen it replaced or
removed it.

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
- `content` reads the whole document, `get` one place, and `elements` the ids of a list, in step with what you show.

**An index would point at another venue as soon as somebody adds one.** So hold on to the `ElementId`.

An `edit` is as good as one write or as many. Each write sees the ones before it, and so does what you read in the block. If the
block throws, nothing is written.

## Share it between phones

A `Quilter` keeps the document in step with everybody in the room. Give each `edit` to its `mutate`, which hands you the newest
document. `insert` returns the id of the new element, so you can find it again:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterSharedDocument -->
```kotlin
// Ann adds a venue at the end of the list, and keeps its id to find it again.
fun addVenue(name: String): ElementId {
    lateinit var added: ElementId
    ann.mutate { doc ->
        doc.edit(ann.replica) {
            added = insert(venues, after = elements(venues).lastOrNull(), JsonContent.Object("name" to JsonContent.Value(name)))
        }
    }
    return added
}
```

**All that you write in one `edit` arrives as one change.** Nobody sees half of it:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterSharedDocument -->
```kotlin
// Bob writes a new name and a price as one change, so nobody sees one without the other.
bob.mutate { doc ->
    doc.edit(bob.replica) {
        set(cafe / "name", JsonContent.Value("Café Rosa"))
        set(cafe / "price", JsonContent.Value(20))
    }
}
```

**Do not make two edits from one and the same document.** They count alike, so each deletes what the other wrote, and no error says
so. `mutate` always gives you the newest one. Without a `Quilter`, `doc.piece { it.edit(replica) { … } }` returns the document with
the change in it: go on with that one.

If an `edit` often has nothing to write, use `mutateOrSkip` and return `null` then. `mutate` sends a small message even for an empty change.

## What travels

Every `edit` returns **the change alone**. A new price for one venue sends that price and the way to it, however long the list is:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdt -->
```kotlin
// Bob changes one price. Only that price travels, however long the list is.
val cafe = byBob.elements(venues).first()
val price = venues / cafe / "price"
val cheaper = byBob.edit(bob) { set(price, JsonContent.Value(20)) }
```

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
`ElementGoneException`. It passes out of `mutate`, and nothing is changed or sent. This is no fault, so tell the user:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterSharedDocument -->
```kotlin
// Bob taps a new price. Says whether the café was still there. Nothing is changed or sent if not.
fun tapPrice(price: Int): Boolean =
    try {
        bob.mutate { doc -> doc.edit(bob.replica) { set(cafe / "price", JsonContent.Value(price)) } }
        true
    } catch (gone: ElementGoneException) {
        false // tell Bob that somebody removed the café
    }
```

- **Catch this type, and not `IllegalStateException`,** which it extends. A closed `Quilter` throws that one too.
- It also comes if something else now stands where the whole list was.
- `remove` of a venue that is gone does nothing. There is nothing to catch.
- `insert` *after* a venue that is gone still works, since the id says where it stood. `insert` into a list *inside* it throws.

More of each, as tests:

**Set and read a value:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="setThenGet" }

**Two people write different fields of one object:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="nestedObjectMerge" }

**A change beats a remove:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="addWinsOverConcurrentRemove" }

**Two values at one place, and one more write that settles it:**

{ src="../../kuilt-crdt/src/commonTest/kotlin/us/tractat/kuilt/crdt/JsonCrdtTest.kt" include-symbol="concurrentScalarWritesProduceMultiValue" }

## Who writes

**Every write is named after the replica that made it, and a name must never be used twice.** If it is, writes get lost on every device. There are two safe ways:

- **A new id at each start of the app.** This is the one to choose. A `Quilter` takes the id of its connection, unless you give it another.
- **The same id again, if you store each write before you send it.** Make the change, store the document with the change in it, and then hand
  the change to `quilter.apply`, with no other edit in between. Storing after `mutate` is too late: that call has sent the write already.

To store a document, encode it with `JsonCrdt.serializer()`.

**The format is not final yet.** Until it is, everybody in a room that shares a document must run the same kuilt version, and the next version may refuse a stored one.

## Limits

- **There is no move.** Remove the element and insert it again. It is a new element then, with a new id. What somebody changes in the old one meanwhile stays at the old place.
- **An `ElementId` has no text form,** so you cannot send one in a message of your own.
- **Numbers are `Double`s.** Above 2<sup>53</sup> not every whole number exists. Write such a one as text.
- **At most 100 levels deep,** and a replica's id has at most 256 bytes. A write past that throws `IllegalArgumentException`.
- **A spot in a list can run full.** That takes hundreds of elements, each put right beside the last one. `insert` then throws `ListSpotFullException`. To
  go on, *one* device sets the whole list again. Let a person start it, because if two do it at once, every element is there twice.
- **A kind of value that this version does not know** reads as `JsonValue.Newer`. Show a placeholder, and leave it as it is. If a peer's kuilt is too new to
  follow at all, `quilter.peersAhead` names it.

## When to use

`JsonCrdt` fits what people edit together and what has parts inside parts: a plan, a form, settings with sections. For a flat map
of values, [LWWMap](crdt-lwwmap.md) is lighter. For long text that several people type in, use [Fugue](crdt-fugue.md).

Many small documents that are shared together are best kept as **one**, with a top-level key for each.

An older kuilt wrote documents in another format. Such a document is refused, with an error that says so. To keep one, write it out as plain
JSON with the build that wrote it, and have one device write that into a new document.
