# Module kuilt-presence

A nearby lobby lists the people around you. When someone walks off, their row should go within a few
seconds, on every phone, even the ones that only heard about them from another phone.

`LeasedPresence` keeps that list. Each device signs "I am here, good for 15 seconds" and says it again
every 5. Devices pass each other's word on. A phone starts a timer when it first hears each one, and
drops the row when the timer runs out.

| Member | What it does |
|---|---|
| `publish(value)` | says this device is here, now and every third of the lease |
| `live` | who else is here, by the key each signs with |
| `leave()` | says goodbye once, so the row goes at once. Call it before `close()` |
| `close()` | stops, and closes the channel |

## What a row is worth

**It is a hint. Never let anyone in because of it.** The signature proves who wrote a row, and not
when. Someone who recorded a device's heartbeats can play them to a newcomer, who then shows that
device for up to one lease for each heartbeat. A phone that was there all along is not fooled: it
counts each heartbeat once.

Between honest devices, a row goes one lease after its author's last heartbeat, plus the time that
heartbeat took to arrive. A phone that was asleep checks its rows within a second of waking.

A newcomer sees an empty list at first. Nobody hands over a copy, so the list fills as each device
next speaks, over about five seconds.

## Setting it up

Open it on a channel of its own, such as one from `NamedMux`, with the same channel name and board
name on every device. The device signs with a `DeviceKey`, so others see the same key each time it
comes back. `LeasedPresence`'s own page has a sample.

`PresenceConfig` holds the lease and the limits. By default a value is at most 1 KiB, a row is never
shown for more than a minute on one heartbeat, and a board remembers 1,024 devices for an hour. When
that memory is full, a newcomer is turned away and nobody already listed is lost.

A neighbour that has stopped reading holds up only itself. `publish` never waits for one. `leave()`
waits until its goodbye is sent, for a third of the lease at most.

The guide page is [Who is here right now](https://tractat-us.github.io/kuilt/guide/presence.html).
The design, with each promise and the test behind it, is in `docs/architecture/presence.md`.
