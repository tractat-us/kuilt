# Keep a document across restarts

Ann closes the app and opens it again tomorrow. The list has to be there, also with no signal. So the app stores the document, and starts with the stored one.

To store a [`JsonCrdt`](crdt-jsoncrdt.md), encode it with `JsonCrdt.serializer()`. The stored document is the `initial` of the next [`Quilter`](crdt-quilter.md):

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterStoredDocument -->
```kotlin
fun start(seam: Seam, scope: CoroutineScope): Quilter<JsonCrdt> {
    val stored = file?.let { Cbor.decodeFromByteArray(JsonCrdt.serializer(), it) } ?: JsonCrdt.empty()
    val list = Quilter(
        seam = seam,
        initial = stored,
        valueSerializer = JsonCrdt.serializer(),
        scope = scope,
        replica = ReplicaId(freshPeerId().value),
        config = cfg, clock = virtualTime, random = Random(seed = 1), // an app leaves these three out
    )
    // Store the document each time it changes, whoever changed it.
    scope.launch { list.state.collect { doc -> file = Cbor.encodeToByteArray(JsonCrdt.serializer(), doc) } }
    return list
}
```

**The new id at each start is what makes this safe.** The app can be killed between a write and the store. Then the others have a write that your file does not
have. You get it back from them, and nothing is lost.

Each id stays in the document for good, at about its own length. With an id like the ones here, 1,000 starts add about 40 kB. If that is too much, keep one id.

## If you want to keep one id

**Every write is named after the id that made it, and a name must never be used twice.** Take the case above, with the same id at the next start. Your file does not know
that write, so your next one gets its name. The others take the two for one, and both can be lost on every phone.

So with an id that stays, **store each write before you send it**:

<!-- verbatim from kuilt-quilter/src/commonSamples/kotlin/us/tractat/kuilt/quilter/QuilterSamples.kt#sampleQuilterStoreThenSend -->
```kotlin
// Make the change, store the document with it, and only then send it. One write at a time.
suspend fun Quilter<JsonCrdt>.storeThenSend(write: JsonEditor.() -> Unit) = oneAtATime.withLock {
    val change = state.value.edit(me, write)
    save(state.value.piece(change))
    apply(change)
}
```

- **One write at a time,** also while the store is busy. Here a `Mutex` sees to that.
- **All writes go this way.** `mutate` sends first, so storing after it is too late.
- `me` is the id that stays. The `Quilter` has an id of its own for what it sends, and gets a new one at each start as before.
- Only one device at a time may write under `me`.

## When you update kuilt

**The format is not final yet.** Until it is, everybody in a room that shares a document must run the same kuilt version, and the next version may refuse a stored one.

**Documents from before the present format are refused,** with an error that says so. Keeping one is your app's own work, as kuilt has no code for it:

1. With the old kuilt, read the document and write it out in a form of your own.
2. With the new kuilt, let *one* device write that into a new document. If two do it, every list element is there twice.
