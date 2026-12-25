# Who is here right now

You open a chess app in a park. It lists the people around you who want a game.
Someone packs up and walks off, and a few seconds later their name goes.

It should go from every phone, even one that never had a link to theirs. And
there is no server to ask.

`LeasedPresence` keeps that list. Each phone says "I'm here, good for 15
seconds", and says it again every 5. Phones pass each other's word on. When a
phone goes quiet, its 15 seconds run out and its row disappears.

## Put yourself on the list {id="code"}

Open a board, say who you are, and draw the list each time it changes:

<!-- verbatim from kuilt-presence/src/commonSamples/kotlin/us/tractat/kuilt/presence/PresenceSamples.kt#sampleLeasedPresence -->
```kotlin
val presence = LeasedPresence.open(
    channel = mux.channel("presence"),
    key = key,
    board = "chess/lobby",
    scope = scope,
    random = random,
    wallClock = wallClock,
    timeSource = timeSource,
)
presence.publish(nickname.encodeToByteArray())
try {
    presence.live.collect { devices -> show(devices.values.map { it.value.decodeToString() }.sorted()) }
} finally {
    presence.close()
}
```

- **`mux`** splits one connection into named channels. Give presence a channel of
  its own, because it reads everything that arrives there. Every phone uses the
  same channel name and the same board name.
- **`key`** is the [device's own key](identity-key-stores.md). It signs what this
  phone says, and it is how the others know the phone again next time.
- **`publish`** carries any small value your app likes, up to 1 KiB: a nickname
  here. Publish again when it changes.
- **`live`** holds the others, by the key each one signs with. It never lists this
  phone.
- **`wallClock`** and **`timeSource`** are `Clock.System` and
  `TimeSource.Monotonic` in an app. A test passes its own.

A new phone starts with an empty list. Nobody hands it a copy, so it fills over
the next five seconds or so, as each of the others speaks.

## Leave politely {id="leaving"}

A phone that vanishes stays listed until its 15 seconds are up. One that says
goodbye goes at once:

<!-- verbatim from kuilt-presence/src/commonSamples/kotlin/us/tractat/kuilt/presence/PresenceSamples.kt#sampleLeavingPresence -->
```kotlin
try {
    presence.leave()
} finally {
    // `leave` throws if the link is already gone. Close either way.
    presence.close()
}
```

`leave()` stops the heartbeats and waits until the goodbye is on its way. If a
neighbour has stopped reading, it gives up after a third of the lease. Then
`close()` ends everything; on its own, it says no goodbye.

The goodbye is said once. A phone that misses it drops the row when the time runs
out, so nothing breaks if you never get the chance to call `leave()`.

## A row is a hint, never a ticket {id="hint"}

**Never let anyone in because they are on this list.** Use it to draw names, sort
them, and offer a "play" button. Then let a [room](identity-rooms.md) decide who
gets in. A room asks each device to sign something fresh, and a list cannot do that.

The signature on a row proves who wrote it. No phone in the middle can invent a
row, change its value, or stretch its time. What the signature does not say is
*when* it was written.

**So a row can be a recording.** Someone who kept a player's old heartbeats can
play them to a phone that has just arrived. That phone shows the player for up to
15 seconds for each one, long after they went home. A phone that was there all
along is not fooled, because it counts each heartbeat once. It remembers an
author for an hour by default, and after that it can be fooled like a newcomer.

When everyone is honest, a row goes one lease after the last heartbeat, plus the
time that heartbeat took to arrive. A phone that was asleep checks its list within
a second of waking.

## Change the timing {id="timing"}

`PresenceConfig(lease = …)` sets how long each word is good for. A phone speaks
three times per lease, so a row survives one lost heartbeat, but not two in a row.
A shorter lease clears people sooner and costs more radio and more signatures.

No phone shows anyone for more than `maxLease`, a minute by default, whatever the
other side asks for. Use the same `maxLease` and `maxValueBytes` on every phone
of a board.

A board remembers 1,024 devices. When it is full it turns newcomers away and keeps
everyone it has. On a board that strangers can reach, one of them can fill it with
made-up keys and keep others off for an hour or more. Nobody already there is lost.

## Is this the one you want? {id="choose"}

| You want to show | Use | Because |
|---|---|---|
| People nearby who might play, before anyone has joined | `LeasedPresence` | It needs no host, and reaches phones you have no link to |
| The players in this game, and who is reconnecting | [`Room.roster`](identity-rooms.md) | The host let each one in, and a dropped player keeps their seat for a while |
| Cursors, or "Ada is typing", among people already together | [`EphemeralMap`](crdt-ephemeralmap.md) | It is small and unsigned, for a group that already trusts each other |
| Devices advertising near you, before you connect to any | [`discoveryRoster`](nw.md) | It only looks, and needs no connection |

The first two work well together: list people with one, then seat them with the
other. Avoid `EphemeralMap` where phones pass each other's entries on. There a
relayed entry can restart the clock of someone who has left.

## Going deeper {id="deeper"}

- [Scaling to many peers](partial-mesh.md): the relay underneath. Presence runs its
  own, so you don't set one up.
- [What identity protects](identity-security.md): the exact bytes a phone signs.
- [The presence design](https://github.com/tractat-us/kuilt/blob/main/docs/architecture/presence.md):
  each promise, the test behind it, and the choices that were turned down.
- The [`:kuilt-presence` API reference](https://tractat-us.github.io/kuilt/api/kuilt-presence/index.html).
