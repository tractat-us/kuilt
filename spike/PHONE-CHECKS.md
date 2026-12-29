# Phone checks for the shared mesh (#4572)

`:kuilt-nw` and `:kuilt-nearby` now run on kuilt's shared mesh. The tests cover that on a Mac and on a model of a radio. This is what only phones can show. A script
on the Mac runs each check and says `PASS`, `FAIL` or `MEASURED`. You plug the phones in, and lend a hand when it asks.

There are two parts, and either can be done without the other: two iPhones, about 30 minutes, and two Android phones, about 40.

## Before you start

- A Mac with Xcode, on the same Wi-Fi as the iPhones. The Android phones need no Mac on their Wi-Fi.
- Both phones on their cables, unlocked, with the screen lock set to *Never* for as long as this takes.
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

On an Android phone this puts two apps, one on this checkout and one on kuilt 0.7.9. On an iPhone, open **nw-spike** once by hand, allow it the local network, and close it.

## Run them

```bash
python3 spike/phone_checks.py iphone  <phone A> <phone B>
python3 spike/phone_checks.py android <phone A> <phone B>
```

Phone A is the one that you name first. The script prints `>>>` when it needs you. Until then leave the phones alone and unlocked.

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
| `background` | Settings comes to the front of B for 25 s | as `freeze` | 2 | |
| `sleep`, `sleep-swapped` | B sleeps for 30 s, and then A does | as `freeze` | 2 each | press the side button, and unlock it again |
| `wifi-off` | | | 1 | switch Wi-Fi off in *Settings*, on both |
| `speed-awdl` to `last-bytes-swapped-awdl` | the first seven again, with the phones talking straight to each other | as above | 11 | |
| `sleep-awdl` | as `sleep` | as `sleep` | 2 | side button |
| `wifi-on` | | | 1 | switch Wi-Fi on again |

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

## What it proves nothing about

- Three or more Android phones. A Nearby session has two.
- A session with a room on it. These checks run on the seam below.
- Any phone or version of the system other than the ones used. `phones.txt` in the folder names both.

## Trying the script without phones

`python3 spike/phone_checks.py mac last-bytes freeze` runs two processes on the Mac in place of the iPhones. It needs `./gradlew -PincludeSpike :spike:linkReleaseExecutableMacosArm64` first.
The Android part has no such stand-in: an emulator has no Bluetooth that Nearby can use.
