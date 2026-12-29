# Share a document between phones

Ann and Bob have the list of venues open, each on their own phone. Both add to it and change it, at the same time and with no signal now and then.

A [`Quilter`](crdt-quilter.md) keeps a [`JsonCrdt`](crdt-jsoncrdt.md) in step with everybody in the room. You give it the document that you start with:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterSharedDocument -->
```kotlin
// At each start of the app: the document that was stored, if there is one. The `Quilter` takes a new id to write under.
fun share(seam: Seam, stored: JsonCrdt = JsonCrdt.empty()) = Quilter(
    seam = seam,
    initial = stored,
    valueSerializer = JsonCrdt.serializer(),
    scope = backgroundScope,
    config = cfg, clock = virtualTime, random = Random(seed = 1), // an app leaves these three out
)
```

**Write under `ann.replica`, the id that the `Quilter` took.** It takes a new one at each start. Do not write under the id of the connection: somebody who joins as
a [persona](identity-personas.md) has the same one every time. An id that is used again can cost writes on every phone. [Why, and the other way](crdt-jsoncrdt-storing.md).

## Write

`mutate` hands you the newest document, and you give it an `edit`. `insert` returns the id of the new element, so you can find it again:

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

- **Do not call `mutate` inside an `edit`,** also not through a helper such as `addVenue`. It throws, because the two writes would delete each other. Let the helper take the `JsonEditor`, and write with that.
- **Use the editor only on the thread that runs the block.**
- **If the block throws, forget the ids that it got.** The next `edit` can give the same id to another element.
- **One `edit` is one message.** The connection may have a limit, `Seam.maxPayloadBytes`. For a larger `edit`, `mutate` throws
  `WriteTooLarge`, and nothing has changed. So write a very large document in several edits. [When a write is too large](crdt-quilter.md#when-a-write-is-too-large) has the rest.
- If an `edit` often has nothing to write, use `mutateOrSkip` and return `null` then. `mutate` sends a small message even for an empty change.

## A tap that comes too late

Somebody removes the venue after the user saw it, and before their tap arrives. Then `set` throws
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
- `insert` *after* a venue that is gone still works, since the id says where it stood. That ends when somebody writes the whole list again: then read
  `elements` again, or the new venue lands somewhere else. `insert` into a list *inside* the venue throws.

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

**Two ticks are one tick, but a tick and an untick are two values.** Your app decides which one it shows:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdtAtOnce -->
```kotlin
// Two ticks are one tick. A tick and an untick are both there, and the app decides what it shows.
val done = JsonPath("done")
fun tick(who: ReplicaId, on: Boolean) = JsonCrdt.empty().piece { it.edit(who) { set(done, JsonContent.Value(on)) } }
check(tick(ann, true).piece(tick(bob, true))[done] == JsonContent.Value(true))
check(tick(ann, true).piece(tick(bob, false))[done] == JsonContent.Value(setOf(JsonValue.Bool(true), JsonValue.Bool(false))))
```

**Two lists at one place become one, with all elements of both.** So do not let each phone write a default list, or everything is there twice:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdtAtOnce -->
```kotlin
// Each phone starts with a list of its own. Then everything is there twice.
val byAnn = JsonCrdt.empty().piece { it.edit(ann) { set(items, list) } }
val byBob = JsonCrdt.empty().piece { it.edit(bob) { set(items, list) } }
check(byAnn.piece(byBob)[items] == JsonContent.List(list.elements + list.elements))
```

Let the phone that opens the room write it.

**Of an object and a list at one place, everybody sees the object.** The list is hidden. So keep one kind at each place:

<!-- verbatim from kuilt-crdt/src/commonSamples/kotlin/us/tractat/kuilt/crdt/CrdtSamples.kt#sampleJsonCrdtAtOnce -->
```kotlin
// One writes an object where the other writes a list. Everybody sees the object, and the list is hidden.
val asObject = JsonCrdt.empty().piece { it.edit(bob) { set(items / "milk", JsonContent.Value(true)) } }
check(byAnn.piece(asObject)[items] == JsonContent.Object("milk" to JsonContent.Value(true)))
```

## When a phone has a newer app

A value of a kind that your version does not know reads as `JsonValue.Newer`. Show a placeholder, and leave it as it is. If somebody's kuilt is too new to
follow at all, `quilter.peersAhead` names them.
