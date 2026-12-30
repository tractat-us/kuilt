# Phone checks for the shared mesh (#4572)

`:kuilt-nw` and `:kuilt-nearby` now run on kuilt's shared mesh. The tests cover that on a Mac and on a model of a radio. This is what only phones can show. A script
on the Mac runs each check and says `PASS`, `FAIL` or `MEASURED`. You plug the phones in, and lend a hand when it asks.

There are two parts, and either can be done without the other: two iPhones, about 30 minutes, and two Android phones, about 40.

## Before you start

- A Mac with Xcode, on the same Wi-Fi as the iPhones. The Android phones need no Mac on their Wi-Fi.
- Both phones on their cables **to that Mac**, and unlocked. Set *Settings → Display & Brightness → Auto-Lock* to *Never* for as long as this takes. A phone that locks itself
  loses all its links at once, and a check then blames kuilt for it.
- iPhones: *Settings → Privacy & Security → Developer Mode* on. And the Mac has to reach each one over its cable, not over Wi-Fi: `xcrun devicectl device info details --device <phone>` says
  `Transport Type: wired`. If it says `localNetwork`, reseat the cable or take another, since some only charge.
- Nobody else runs these checks nearby. Two pairs would find each other.
- For the Android part: *Developer options* → *USB debugging* on, Bluetooth, Wi-Fi and Location on, and airplane mode off.

Find the names of the phones:

```bash
xcrun devicectl list devices     # iPhones: the Identifier column
~/Library/Android/sdk/platform-tools/adb devices     # Android phones: the first column
```

Install the apps, from the root of the checkout. The first build takes some minutes.

```bash
python3 spike/phone_checks.py install iphone  <phone A> <phone B>
python3 spike/phone_checks.py install android <phone A> <phone B>
```

On an Android phone this puts two apps, one on this checkout and one on kuilt 0.7.9.

On an iPhone, with Wi-Fi on, open **nw-spike** once by hand, allow it the local network, and close it. Do this after every install:

- iOS may ask Apple whether it can trust the app, and needs the internet for that. Without it the app does not start, and the log says `has not been explicitly trusted by the
  user`. Turn Wi-Fi on and install it again. That helped each time, also where *Settings → General → VPN & Device Management* had nothing to verify. An older iPhone may need it after every install.
- Without the local network the app runs and never finds anybody.

### When the phones are on another Mac

The checks run over SSH on the Mac that has the cables, and so does an install of an app that is already signed. **Signing does not:** `codesign` stops with
`errSecInternalComponent`, because an SSH session cannot use the keychain. Run `install` in a Terminal window on that Mac. The checks that need a hand want that window too, since they wait
for Enter.

## Run them

```bash
python3 spike/phone_checks.py iphone  <phone A> <phone B>
python3 spike/phone_checks.py android <phone A> <phone B>
```

Phone A is the one that you name first. The script prints `>>>` when it needs you, says which model it means, and waits until you press Enter. There is no hurry: a check that waits for
you can wait an hour or two. Until it asks, leave the phones alone and unlocked.

The line at the bottom moves for as long as the script is at work. It says which check it is, how many there are, and about how long this one still takes. When it is your turn that line is gone, the
Terminal beeps, and `YOUR TURN` stands there. After Enter it says `Got it`.

Press the side button of the phone that it names, and of no other. The other one is sending, and when it goes dark the check shows nothing.

To run one check again, put its name behind: `… iphone <phone A> <phone B> sleep last-bytes`.

**When it is done,** send back the folder that it names last, `phone-checks/<time>/`. `summary.txt` in there has every verdict, and beside it is what each phone said. A `FAIL` needs no
second try from you, though one more run of that check tells whether it always fails.

## The iPhones

Each check runs a third peer on the Mac beside the two phones, except where it says *two*.

| Check | What happens | It passes if | Minutes | You |
|---|---|---|---|---|
| `speed` | *Two.* A sends as fast as it can for 20 s | nothing is missing. The speed is measured | 1 | |
| `freeze`, `freeze-swapped` | One phone's app is stopped for 25 s while the other sends, and goes on again | it leaves within 15 s, is back within 15 s, and leaves only once. The Mac misses no frame | 2 each | |
| `greeting-3s`, `greeting-15s` | *Two.* One app is stopped just as its link has connected, for 3 or 15 s | the two meet within 15 s of its waking | 1 each | |
| `last-bytes`, `last-bytes-swapped` | *Two.* 20 times: a session, 200 frames, a `flush`, and goodbye. The reader is busy | all 200 arrive each time, and each `flush` says `Drained` | 2 each | |
| `timers` | No links. Each app is idle for 18 s, and then computes on every core for 28 s | how late timers fire is measured: a plain and a strict one, idle and busy, and then each way to wait 100 ms | 1 | |
| `background` | Settings comes to the front of B for 25 s | as `freeze` | 2 | |
| `sleep`, `sleep-swapped` | B sleeps for 30 s, and then A does | as `freeze` | 2 each | press the side button and then Enter, and later unlock it and press Enter |
| `wifi-off` | The phones leave their network, and keep the radio | | 1 | tap Wi-Fi in *Control Center*, on both. Not in *Settings*: that switches off the radio that the next checks need |
| `speed-awdl` to `last-bytes-swapped-awdl` | the first seven again, with the phones talking straight to each other | as above | 11 | |
| `sleep-awdl` | as `sleep` | as `sleep` | 2 | as `sleep` |
| `wifi-on` | | | 1 | tap Wi-Fi in *Control Center* again |

`speed-awdl` answers whether 256 KiB on the way is enough without a router. Compare it with `speed`. A tenth or less would mean that it is not.

## The Android phones

| Check | What happens | It passes if | Minutes | You |
|---|---|---|---|---|
| `meet`, `meet-swapped` | A sends messages of 1 MiB for a minute, in payloads of exactly 32 KiB | none is missing or damaged, the link stays, and the speed gets over 1 MB/s. That is Nearby moving to Wi-Fi | 2 each | |
| `last-bytes`, `last-bytes-swapped` | 20 times: a session, 200 frames, a `flush`, and goodbye. The reader is busy | all 200 arrive each time, and each `flush` says `Drained` | 3 each | |
| `no-flush` | the same without the `flush` | measured: how much a disconnect throws away | 3 | |
| `slow-bluetooth` | Wi-Fi off. B takes half a second over each frame | B gets every frame, and stays in the session | up to 7 | |
| `beside-bluetooth` | Wi-Fi off. Words of 12 bytes beside messages of 1 MiB | neither phone hears nothing from the other for 10 s. A session gives up a phone after 15 | 3 | |
| `background` | B shows its home screen for a minute | measured: whether Android stops the app, and when A lets it go | 3 | |
| `dark` | B's screen is off for a minute | the same | 3 | |
| `old-joins`, `old-hosts` | the new build beside kuilt 0.7.9 | neither lists the other | 1 each | |
| `quit-joining`, `quit-hosting` | A breaks off while the two connect, from 0 ms to 1 s after it asked for the connection or accepted it: 12 times as it joins, 6 times as it hosts. Then the two meet properly | they meet, and B never waits in vain for a phone that had broken off | about 2 each | |
| `walk` | Wi-Fi off. B goes out of range and comes back | each phone notices within 40 s of the last sign of the other | 6 | take B off its cable, walk until its screen is red, and bring it back |

**If a check says `KUILT GAVE THE LINK UP`, that line is the find.** `the far end sent payload 7, and 5 was next`, or `the radio lost a payload`, means that Nearby lost a payload and kept
the link. Nobody knows yet whether it ever does. kuilt ends the session then, because the message would be damaged.

**If `quit-joining` or `quit-hosting` fails,** a hang-up right behind a request or an accept does not count for Nearby, and a connection stays open that no session has. kuilt can only
make the two calls in the right order, since Google's library goes on with a call whose caller has gone.

## Reading a failure

Everything is in `phone-checks/<time>/<check>/`, with a folder for each peer: `console.log` is what the app said while it ran, and `run.log` is the file that the phone kept. `devicectl.log` has
what the Mac asked of the phone. The lines that begin with 13 digits have the time in milliseconds, so lines of different peers can be put side by side.

First see whether the check did what it was to do. These have looked like faults of kuilt, and were none:

| What you see | What it was |
|---|---|
| the phones never meet, and `nw.path.update` says `Cellular` or `NotAvailable` | Wi-Fi was off in *Settings*. That switches the radio off, and there is no direct link without it. For the `-awdl` checks it has to be *Control Center*, which only leaves the network |
| `The peer is no longer reachable` or `This device is not currently reachable` in a `console.log`, once Wi-Fi is off | the Mac had that phone over Wi-Fi and not over the cable. See *Before you start* |
| the two phones never meet, but both meet the Mac | the same. Each phone reaches its Mac over the cable |
| `nw.listen FAILED … code=-65569`, and every link of one phone ends with `code=53` in the same moment | that phone was locked, or locked itself. If it is not the one that was to sleep, run the check again |
| an empty `console.log`, or `RequestDenied … Security` in it | the app was not trusted (see *Before you start*). The other phone waits in vain |
| `sent 0`, and then nothing | the sending phone was itself stopped. Its app was not in front |
| frames missing on the Mac in a check with `sleep`, and the sender's `peers=1` | the sender was alone, and sent to nobody. A frame goes to those who are there |

Then look at the peers, in this order: did they find each other (`nw.api.browse-result`), did they connect (`nw.seam.link … Live`), who left first (`peers=`), and why (`nw.seam.stalled`,
`nw.api.state.error`).

### When the log does not say enough

Add `println` lines with the time in milliseconds to the code that you suspect, and build the app from that. `println` reaches `console.log`, and the system log does not. Then:

1. Copy the build beside the normal one, so that both stay installable, and keep the lines out of any commit.
2. Try the new lines on the Mac first: `spike/build/bin/macosArm64/releaseExecutable/spike.kexe gather busy=1 seconds=10`.
3. Install it on **both** phones, run the one check, and line up the two logs by time.
4. Install the normal app again.

**A program on a Mac is not an app.** An app starts its work from the main thread, and its work takes over that thread's high priority. A program in a Terminal has one lower priority for everything. So a
fault that depends on load may show on phones alone, until you give the Mac's peer an app's priority with `app=1`. It also needs more busy coroutines than the Mac has cores:
`spike.kexe timers app=1 busy=44 seconds=5`. A fault of sleep or of a radio needs phones.

## What the phones have taught us

- **After a `delay`, a coroutine may never go on while the app computes** (30 December 2026, iPhone 17 Pro with iOS 27.3 and iPhone XS with iOS 18.7, six cores each). With up to five coroutines that compute
  without a pause, it goes on 165 ms late at worst. With seven it did not go on at all in 9 seconds. The timer itself is on time. But what it wakes gets the timer thread's priority, which is lower than
  that of work an app starts from its main thread. On `Dispatchers.Default` the higher priority goes first, for as long as there is any. Coroutines that other work wakes, such as an arriving frame, are at most
  40 ms late. `timers` measures all of this.
- **`last-bytes` failed because of that, and passes now** ([#4978](https://github.com/tractat-us/kuilt/issues/4978)). The reader had every frame, but the word that it had the last few waited for a 100 ms timer. It
  went out 10.7 s later, and the sender lets go after 10 s. kuilt's reports, its clocks and the end of a closed connection now wait on a queue that gets its turns. On the evening of 30 December the
  same two phones passed all four `last-bytes` checks with all of that in. All 16,000 frames of 80 rounds arrived, and the longest time between two flushes was 1.9 s.
- **A strict timer gains about 1 ms on a phone whose app is in front.** An ordinary one was at most 3.4 ms late, idle or busy. On a virtual Mac with 3 cores the two differ by more than a tenth of a second:
  [link-stall.md](../docs/architecture/link-stall.md) has the figures. What a strict timer costs in battery is not measured.
- **What two phones do about a pause storm and a stopped reader** is in [link-stall.md](../docs/architecture/link-stall.md) and [nw-send.md](../docs/architecture/nw-send.md).

## What it proves nothing about

- Three or more Android phones. A Nearby session has two.
- A session with a room on it. These checks run on the seam below.
- Any phone or version of the system other than the ones used. `phones.txt` in the folder names both.

## Trying the script without phones

`python3 spike/phone_checks.py mac last-bytes freeze` runs two processes on the Mac in place of the iPhones. It needs `./gradlew -PincludeSpike :spike:linkReleaseExecutableMacosArm64` first.
The Android part has no such stand-in: an emulator has no Bluetooth that Nearby can use.
