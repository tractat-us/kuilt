#!/usr/bin/env python3
"""Runs the checks of PHONE-CHECKS.md and says for each whether it passed.

    phone_checks.py install iphone  <phone A> <phone B>
    phone_checks.py install android <serial A> <serial B>
    phone_checks.py iphone  <phone A> <phone B> [check ...]
    phone_checks.py android <serial A> <serial B> [check ...]
    phone_checks.py mac [check ...]        two processes on this Mac in place of the iPhones, to try the script

With no check named it runs all of them, and says when it needs a hand. Everything it saw is in phone-checks/<time>/.
"""
import calendar
import json
import os
import pathlib
import re
import shutil
import signal
import subprocess
import sys
import termios
import threading
import time

HERE = pathlib.Path(__file__).resolve().parent
OUT = pathlib.Path.cwd() / "phone-checks" / time.strftime("%Y%m%dT%H%M%S")
MAC = HERE / "build/bin/macosArm64/releaseExecutable/spike.kexe"
IPHONE_APP = "us.tractat.spike.nw"
ANDROID_APP = "us.tractat.spike.nearby"
OLD_KUILT = "0.7.9"
RESULTS = []
MODELS = {}
# Android Studio installs it here, and does not put it on the PATH.
ADB = shutil.which("adb") or str(pathlib.Path.home() / "Library/Android/sdk/platform-tools/adb")


def now():
    return int(time.time() * 1000)


class Progress:
    """One line at the bottom of the Terminal window that moves for as long as the script does. While it waits for a person, it says that instead."""

    # How long a check takes, without the time a person needs.
    USUAL = {"speed": 30, "freeze": 75, "greeting": 25, "last-bytes": 115, "timers": 55, "background": 75, "sleep": 75,
             "meet": 105, "no-flush": 150, "slow-bluetooth": 300, "beside-bluetooth": 135, "dark": 165, "old": 55, "quit": 120, "walk": 330}

    def __init__(self):
        self.lock = threading.RLock()
        self.moves = sys.stdout.isatty()
        self.check = None
        self.doing = ""
        self.place = ""
        self.usual = 60
        self.spent = 0.0
        self.since = None
        self.turn = 0

    def begin(self, check, place):
        with self.lock:
            self.check, self.place, self.doing = check, place, "starting the apps"
            self.usual = next((seconds for name, seconds in self.USUAL.items() if check.startswith(name)), 60)
            self.spent, self.since = 0.0, time.time()
        if self.moves and not self.turn:
            self.turn = 1
            threading.Thread(target=self.move, daemon=True).start()

    def end(self):
        self.hold()
        with self.lock:
            self.check = None

    def hold(self):
        """A person's time does not count."""
        with self.lock:
            if self.since:
                self.spent, self.since = self.spent + time.time() - self.since, None
            self.wipe()

    def go_on(self):
        with self.lock:
            self.since = time.time()

    def wipe(self):
        if self.moves:
            sys.stdout.write("\r\033[K")
            sys.stdout.flush()

    def tell(self, text):
        with self.lock:
            self.wipe()
            print(text, flush=True)

    def line(self):
        spent = self.spent + time.time() - self.since
        full = min(20, int(20 * spent / self.usual))
        left = f"about {clock(self.usual - spent)} left" if spent < self.usual else "longer than usual, and still at it"
        return f"{'|/-' + chr(92)}"[self.turn % 4] + f" {self.place} {self.check} [{'#' * full}{'.' * (20 - full)}] {clock(spent)}, {left}: {self.doing}"

    def move(self):
        while True:
            with self.lock:
                if self.check and self.since:
                    self.turn += 1
                    # A line that wraps cannot be wiped.
                    sys.stdout.write("\r\033[K" + self.line()[:shutil.get_terminal_size().columns - 1])
                    sys.stdout.flush()
            time.sleep(0.25)


def clock(seconds):
    return f"{int(seconds) // 60}:{int(seconds) % 60:02}"


PROGRESS = Progress()


def pause(seconds, doing):
    PROGRESS.doing = doing
    time.sleep(seconds)


def ask(text):
    PROGRESS.tell(f"\n>>> {text}")


def wait_for_enter(text, when=""):
    PROGRESS.hold()
    if sys.stdin.isatty():
        # An Enter from before this question is no answer to it.
        termios.tcflush(sys.stdin, termios.TCIFLUSH)
    # The bell, for somebody who has turned to something else.
    ask(f"YOUR TURN. {text}\n    Then press Enter here{' ' + when if when else ''}.\a")
    input()
    PROGRESS.tell("    Got it. You can leave the phones alone until the next >>>.\n")
    PROGRESS.go_on()


def verdict(check, passed, detail):
    """`passed` is None for a measurement, which has no pass or fail."""
    word = "MEASURED" if passed is None else "PASS" if passed else "FAIL"
    RESULTS.append((check, word, detail))
    PROGRESS.tell(f"{word:8} {check}: {detail}")


class Peer:
    """One app that runs. Its lines are read from `console` while it runs, and from `log()` afterwards."""

    def __init__(self, name, folder):
        self.name = self.label = name
        self.folder = folder / name
        self.folder.mkdir(parents=True, exist_ok=True)
        self.console = self.folder / "console.log"
        self.process = None

    def saw(self, text):
        return self.console.exists() and text in self.console.read_text(errors="replace")

    WAITS = {"READY": "the peers look for each other", "PROBE-END": "the apps are at work", "STOPPING": "the phones connect"}

    def wait(self, text, seconds):
        PROGRESS.doing = self.WAITS.get(text, "waiting")
        until = time.time() + seconds
        while time.time() < until:
            if self.saw(text):
                return True
            time.sleep(0.2)
        return False

    def spawn(self, command, **more):
        # Without a keyboard of its own: `devicectl --console` reads it, and takes the Enter that is meant for this script.
        self.process = subprocess.Popen(command, stdin=subprocess.DEVNULL, stdout=open(self.console, "w"), stderr=subprocess.STDOUT, **more)

    def pid(self):
        found = re.search(r"\] pid=(\d+)", self.console.read_text(errors="replace"))
        return int(found[1]) if found else None

    def end(self):
        if self.process and self.process.poll() is None:
            self.process.kill()  # Only what this script started, by its own handle (#2537).


class MacPeer(Peer):
    def start(self, *arguments, console=True):
        home = self.folder / "home"
        (home / "Documents").mkdir(parents=True, exist_ok=True)
        self.spawn([str(MAC), *arguments], env={**os.environ, "CFFIXED_USER_HOME": str(home)})

    def stop(self, way):
        self.process.send_signal(signal.SIGSTOP)

    def resume(self, way):
        self.process.send_signal(signal.SIGCONT)

    def log(self):
        files = sorted((self.folder / "home/Documents").glob("suite-*.log"))
        return files[-1].read_text(errors="replace") if files else ""


class IPhone(Peer):
    def __init__(self, name, folder, device):
        super().__init__(name, folder)
        self.device = device
        self.launched = None
        # A person sees a model, and not a letter.
        self.label = f"{name}, the {MODELS.get(device, 'iPhone')},"

    def devicectl(self, *arguments):
        done = subprocess.run(["xcrun", "devicectl", "device", *arguments, "--timeout", "20"], stdin=subprocess.DEVNULL, capture_output=True, text=True)
        with open(self.folder / "devicectl.log", "a") as log:
            log.write(f"{now()} {' '.join(arguments)}\n{done.stdout}{done.stderr}\n")
        return done.returncode == 0

    def start(self, role, *arguments, console=True):
        """A console keeps an app alive that iOS would suspend. So a phone that iOS is to stop has none."""
        command = ["process", "launch", "--terminate-existing", "--device", self.device]
        if console:
            self.spawn(["xcrun", "devicectl", "device", *command, "--console", IPHONE_APP, "stall-" + role, *arguments])
            return
        answer = self.folder / "launch.json"
        if not self.devicectl(*command, "--json-output", str(answer), IPHONE_APP, "stall-" + role, *arguments):
            sys.exit(f"could not start the app on {self.device}. Is it unlocked, on its cable, and installed? See {self.folder}/devicectl.log")
        self.launched = json.loads(answer.read_text())["result"]["process"]["processIdentifier"]

    def stop(self, way):
        if way == "background":
            self.devicectl("process", "launch", "--device", self.device, "com.apple.Preferences")
        else:
            self.devicectl("process", "suspend", "--device", self.device, "--pid", str(self.launched or self.pid()))

    def resume(self, way):
        if way == "background":
            self.devicectl("process", "launch", "--device", self.device, IPHONE_APP)
        else:
            self.devicectl("process", "resume", "--device", self.device, "--pid", str(self.launched or self.pid()))

    def end(self):
        super().end()
        if self.launched:
            self.devicectl("process", "terminate", "--device", self.device, "--pid", str(self.launched), "--kill")

    def log(self):
        self.devicectl("copy", "from", "--device", self.device, "--domain-type", "appDataContainer", "--domain-identifier", IPHONE_APP,
                       "--source", "Documents", "--destination", str(self.folder / "pulled"))
        files = sorted((self.folder / "pulled").rglob("suite-*.log"), key=lambda file: file.name)
        return files[-1].read_text(errors="replace") if files else ""


class Android(Peer):
    old = False

    def __init__(self, name, folder, serial):
        super().__init__(name, folder)
        self.serial = serial

    def adb(self, *arguments):
        return subprocess.run([ADB, "-s", self.serial, *arguments], stdin=subprocess.DEVNULL, capture_output=True, text=True).stdout

    @property
    def app(self):
        return ANDROID_APP + (".old" if self.old else "")

    def start(self, *arguments, console=True):
        self.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        self.adb("shell", "am", "force-stop", ANDROID_APP)
        self.adb("shell", "am", "force-stop", ANDROID_APP + ".old")
        self.adb("logcat", "-c")
        self.spawn([ADB, "-s", self.serial, "logcat", "-v", "raw", "kuilt-check:V", "AndroidRuntime:E", "*:I"])
        answer = self.adb("shell", "am", "start", "-n", f"{self.app}/{ANDROID_APP}.MainActivity", "--es", "run", f"'{' '.join(arguments)}'")
        if "Error" in answer:
            sys.exit(f"could not start {self.app} on {self.serial}: {answer}")

    def end(self):
        super().end()
        self.adb("shell", "am", "force-stop", self.app)

    def wifi(self, on):
        self.adb("shell", "svc", "wifi", "enable" if on else "disable")

    def log(self):
        return self.console.read_text(errors="replace")


# ── reading a log ───────────────────────────────────────────────────────────────

SAID = re.compile(r"(\d{13}) \[\w+\] (.*)")


class Log:
    def __init__(self, peer):
        text = peer.log()
        (peer.folder / "run.log").write_text(text)
        self.text = text
        self.said = [(int(found[1]), found[2]) for found in map(SAID.search, text.splitlines()) if found]

    def lines(self, start, since=0):
        return [(at, text) for at, text in self.said if text.startswith(start) and at >= since]

    def rosters(self, since=0):
        return [(at, int(re.match(r"peers=(\d+)", text)[1])) for at, text in self.lines("peers=", since)]

    def numbers(self, start, since=0):
        return [int(re.search(r"\d+", text[len(start):])[0]) for _, text in self.lines(start, since)]

    def heard(self):
        found = [re.match(r"HEARD (\d+) frames of (\d+) bytes in (\d+)ms", text) for _, text in self.lines("HEARD ")]
        return tuple(map(int, found[-1].groups())) if found else (0, 0, 0)

    def rate(self):
        _, size, took = self.heard()
        return size / 1e6 / (took / 1000) if took else 0.0


def first(rosters, wanted):
    return next((at for at, size in rosters if wanted(size)), None)


def seconds(milliseconds):
    return "never" if milliseconds is None else f"{milliseconds / 1000:.1f} s"


# ── iPhones ─────────────────────────────────────────────────────────────────────


class Rig:
    """The two phones, and this Mac as the third peer. A and B can change places."""

    def __init__(self, make):
        self.make = make

    def peers(self, check, swap=False):
        folder = OUT / check
        a, b = self.make(folder)
        return (b, a, MacPeer("mac", folder)) if swap else (a, b, MacPeer("mac", folder))


def stopped(rig, check, way, swap=False, away=25, after=30):
    """One phone talks, the other is stopped for a while, and the Mac goes on reading."""
    talker, reader, mac = rig.peers(check, swap)
    by_hand = way == "sleep"
    # A person may be called away between two prompts. So the peers go on until they are ended, and the clocks start when Enter is pressed.
    lasts = "seconds=7200" if by_hand else "seconds=150"
    try:
        mac.start("read", lasts)
        reader.start("read", lasts, console=False)
        talker.start("send", "gap=100", lasts if by_hand else f"seconds={5 + away + after}")
        if not talker.wait("READY", 90):
            return verdict(check, False, "the three never met")
        met_at = now()
        pause(5, "all have met")
        asked_at = now()
        if by_hand:
            wait_for_enter(f"There is no hurry. PRESS THE SIDE BUTTON of phone {reader.label} so that it goes dark.", "at once")
        stop_at = now()
        if not by_hand:
            reader.stop(way)
        pause(away, "one phone is away, and the others go on")
        if by_hand:
            wait_for_enter(f"There is no hurry. UNLOCK phone {reader.label} and leave it unlocked.", "at once")
        back_at = now()
        if by_hand:
            pause(after, "the phone is back, and catches up")
        else:
            reader.resume(way)
            talker.wait("PROBE-END", after + 60)
        ended_at = now()
    finally:
        for peer in (talker, reader, mac):
            peer.end()
    log, mac_log = Log(talker), Log(mac)
    Log(reader)
    verdict(check, *judged(log, mac_log, met_at, asked_at if by_hand else stop_at, stop_at, back_at, ended_at, by_hand))


def judged(log, mac_log, met_at, asked_at, stop_at, back_at, ended_at, by_hand):
    """Whether one phone left once and came back once. What was before they met, or after the check ended them, does not count."""
    rosters = [(at, size) for at, size in log.rosters(asked_at) if at < ended_at]
    # By hand, the phone may be dark, or back, before Enter is pressed.
    gone = first(rosters, lambda size: size < 3)
    since = gone if by_hand else max(back_at, gone or 0)
    home = first([(at, size) for at, size in rosters if at >= since], lambda size: size == 3) if gone else None
    again = [at for at, size in rosters if home and at > home and size < 3]
    # A jump to 0 is a new talker: the Mac had first heard one that an earlier check left running.
    jumps = [at for at, text in mac_log.lines("JUMP", met_at) if at < ended_at and not text.endswith(" to 0")]
    silence = max(mac_log.numbers("SILENCE", met_at), default=0)
    dials = len([1 for at, text in stamped(log.text) if "nw.api.connect.dial" in text and stop_at <= at <= back_at])
    detail = (f"it left {seconds(gone and max(0, gone - stop_at))} after it stopped, and was back {seconds(home and max(0, home - back_at))} after it woke. "
              f"It left again {len(again)} times. {dials} dials meanwhile. The Mac missed {len(jumps)} frames, and its longest silence was {seconds(silence)}")
    return bool(gone and home and gone - stop_at <= 15_000 and home - back_at <= 15_000 and not again and not jumps and silence <= 11_000), detail


def stamped(text):
    """The lines of the fabric have the time in front, as ISO 8601 in UTC."""
    for line in text.splitlines():
        found = re.match(r"(\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d)\.(\d{3})Z (.*)", line)
        if found:
            at = time.strptime(found[1] + " UTC", "%Y-%m-%dT%H:%M:%S %Z")
            yield (calendar.timegm(at) * 1000 + int(found[2]), found[3])


def greeting(rig, check, away, swap=False):
    """One phone stops as its link has connected, and before it has said who it is."""
    talker, reader, _ = rig.peers(check, swap)
    try:
        talker.start("send", "room=2", "gap=100", "seconds=5")
        pause(3, "starting the apps")
        reader.start("read", "room=2", f"seconds={away + 40}", "stopAt=greeting")
        if not reader.wait("STOPPING", 60):
            return verdict(check, False, "the phones never connected")
        pause(away, "one phone stands still")
        back_at = now()
        reader.resume("freeze")
        talker.wait("READY", 60)
        talker.wait("PROBE-END", 30)
    finally:
        for peer in (talker, reader):
            peer.end()
    log = Log(talker)
    Log(reader)
    ready = next((at for at, _ in log.lines("READY")), None)
    given_up = log.text.count("nw.seam.link-not-opened")
    took = ready and ready - back_at
    verdict(check, bool(ready and took <= 15_000), f"they met {seconds(took)} after it woke. The other phone gave up {given_up} greetings meanwhile")


def last_bytes(rig, check, swap=False):
    talker, reader, _ = rig.peers(check, swap)
    try:
        reader.start("gather", "busy=1", "seconds=100")
        pause(3, "starting the apps")
        talker.start("burst", "room=2", "rounds=20", "frames=200")
        talker.wait("PROBE-END", 95)
        reader.wait("PROBE-END", 110)
    finally:
        for peer in (talker, reader):
            peer.end()
    rounds(check, Log(talker), Log(reader), frames=200)


def rounds(check, sent, read, frames, flushed=True):
    left = [number for number in sent.numbers("ROUND ")]
    got = {}
    for _, text in read.lines("GOT "):
        for number, count in re.findall(r"(\d+):(\d+)", text):
            got[int(number)] = got.get(int(number), 0) + int(count)
    short = {number: got.get(number, 0) for number in left if got.get(number, 0) != frames}
    arrived = [got.get(number, 0) for number in left]
    if not flushed:
        return verdict(check, None if left else False, f"{len(left)} times {frames} frames and then goodbye, without a flush. Of each round arrived: {arrived}")
    unsure = [text for _, text in sent.lines("FLUSH ") if "Drained" not in text]
    detail = f"{len(left)} times {frames} frames, a flush and then goodbye. Not whole: {short or 'none'}. Flushes that did not say Drained: {unsure or 'none'}"
    verdict(check, len(left) == 20 and not short and not unsure, detail)


def timers(rig, check):
    """No links. How late a plain and a strict timer fire, idle and busy, and how late a coroutine goes on after a wait of 100 ms while the app computes."""
    a, b, _ = rig.peers(check)
    try:
        for phone in (a, b):
            phone.start("timers", "busy=1", "seconds=10")
        for phone in (a, b):
            phone.wait("PROBE-END", 75)
    finally:
        for phone in (a, b):
            phone.end()
    for phone in (a, b):
        rows = re.findall(r"STRICT-TIMER (\S+) wait=(\d+) (\S+) median=(\S+)ms worst=(\S+)ms", phone.console.read_text(errors="replace"))
        PROGRESS.tell("\n".join([f"\n{phone.label.rstrip(',')}: how late a timer fires, in ms", f"  {'app':5} {'wait':>7} {'timer':7} {'median':>7} {'worst':>7}"]
                                + [f"  {load:5} {wait + ' ms':>7} {kind:7} {median:>7} {worst:>7}" for load, wait, kind, median, worst in rows]))
        verdict(f"{check}-{phone.name}", None if len(rows) == 8 else False,
                "; ".join(f"{load} {wait} ms {kind}: median {median}, worst {worst}" for load, wait, kind, median, worst in rows) or "said nothing")
    said = {phone.name: re.findall(r"TIMER (\S+) ended=(\d+) .*worst=(\d+)ms", phone.console.read_text(errors="replace")) for phone in (a, b)}
    verdict(check, None if all(said.values()) else False,
            ". ".join(f"{name}: " + (", ".join(f"{way} {ended} ended, {worst} ms late at worst" for way, ended, worst in ways) or "said nothing") for name, ways in said.items()))


def speed(rig, check, swap=False):
    talker, reader, _ = rig.peers(check, swap)
    try:
        reader.start("read", "seconds=45")
        pause(3, "starting the apps")
        talker.start("send", "room=2", "gap=0", "seconds=20")
        reader.wait("PROBE-END", 90)
    finally:
        for peer in (talker, reader):
            peer.end()
    Log(talker)
    log = Log(reader)
    jumps = log.lines("JUMP")
    paths = sorted(set(re.findall(r"nw\.path\.update .*?interfaces=(\[[^]]*])", log.text)))
    verdict(check, False if jumps or not log.heard()[0] else None,
            f"{log.rate():.1f} MB/s in frames of 64 KiB, {len(jumps)} missing. The phone's network: {', '.join(paths) or 'not told'}")


def iphones(rig, wanted, hands):
    def all_of(suffix=""):
        return {
            "speed" + suffix: lambda name: speed(rig, name),
            "freeze" + suffix: lambda name: stopped(rig, name, "freeze"),
            "freeze-swapped" + suffix: lambda name: stopped(rig, name, "freeze", swap=True),
            "greeting-3s" + suffix: lambda name: greeting(rig, name, 3),
            "greeting-15s" + suffix: lambda name: greeting(rig, name, 15, swap=True),
            "last-bytes" + suffix: lambda name: last_bytes(rig, name),
            "last-bytes-swapped" + suffix: lambda name: last_bytes(rig, name, swap=True),
        }

    checks = all_of()
    checks["timers"] = lambda name: timers(rig, name)
    if hands:
        checks["background"] = lambda name: stopped(rig, name, "background")
        checks["sleep"] = lambda name: stopped(rig, name, "sleep", away=30)
        checks["sleep-swapped"] = lambda name: stopped(rig, name, "sleep", swap=True, away=30)
        checks["wifi-off"] = lambda name: wait_for_enter(
            "There is no hurry. On BOTH phones: open Control Center and tap Wi-Fi, so that the phone leaves its network. NOT in Settings: that switches the radio\n"
            "    off, and the phones cannot reach each other without it. Bluetooth stays on, and both stay on their cables and unlocked.")
        checks.update(all_of("-awdl"))
        checks["sleep-awdl"] = lambda name: stopped(rig, name, "sleep", away=30)
        checks["wifi-on"] = lambda name: ask("Done with the iPhones. Tap Wi-Fi in Control Center again, on both.")
    run(checks, wanted)


# ── Android ─────────────────────────────────────────────────────────────────────


def nearby_pair(serials, check, swap=False):
    folder = OUT / check
    a, b = Android("a", folder, serials[0]), Android("b", folder, serials[1])
    return (b, a) if swap else (a, b)


def nearby_talk(serials, check, talk, read, limit, wifi=True, swap=False, meanwhile=None):
    """The talker hosts and the reader joins. Returns both logs, or nothing if they never met."""
    talker, reader = nearby_pair(serials, check, swap)
    for phone in (talker, reader):
        phone.wifi(wifi)
    pause(5, "starting the apps")
    try:
        talker.start("talk", *talk)
        pause(3, "starting the apps")
        reader.start("read", *read)
        if not talker.wait("READY", 60):
            verdict(check, False, "the phones never met")
            return None
        if meanwhile:
            meanwhile()
        reader.wait("PROBE-END", limit)
        talker.wait("PROBE-END", 30)
    finally:
        for phone in (talker, reader):
            phone.end()
            phone.wifi(True)
    return Log(talker), Log(reader)


def cuts(log):
    """Why kuilt gave up a link of its own accord. A payload that Nearby lost is one of the reasons, and "payload 7, and 5 was next" is what it looks like."""
    return re.findall(r"nearby\.seam\.(?:link-cut|stalled|stream-failed) .*", log.text)


def why_cut(*logs):
    found = [line for log in logs for line in cuts(log)]
    return f"KUILT GAVE THE LINK UP: {'; '.join(found)}. " if found else ""


def nearby_meet(serials, check, swap=False):
    logs = nearby_talk(serials, check, ["frame=1048576", "gap=0", "seconds=60"], ["seconds=90"], 120, swap=swap)
    if not logs:
        return
    talker, reader = logs
    rates = reader.numbers("RATE ")
    bad = len(reader.lines("JUMP")) + len(reader.lines("DAMAGED"))
    frames = reader.heard()[0]
    bad += len(cuts(talker) + cuts(reader))
    verdict(check, frames > 0 and not bad and max(rates, default=0) > 1_000,
            f"{frames} messages of 1 MiB, {bad} missing, damaged, or the end of the link. {why_cut(talker, reader)}KB/s, every 5 s: {rates}. Over 1000 is Wi-Fi, and Bluetooth is under 300")


def nearby_last_bytes(serials, check, swap=False, flush=True):
    leaver, reader = nearby_pair(serials, check, swap)
    try:
        leaver.start("burst", "rounds=20", "frames=200", f"flush={int(flush)}")
        pause(3, "starting the apps")
        reader.start("gather", "rounds=20", "busy=1")
        reader.wait("PROBE-END", 400)
    finally:
        for phone in (leaver, reader):
            phone.end()
    rounds(check, Log(leaver), Log(reader), frames=200, flushed=flush)


def nearby_beside(serials, check):
    """Small words beside messages of 1 MiB, over Bluetooth. A session gives up a phone that it has not heard for 15 s."""
    logs = nearby_talk(serials, check, ["frame=1048576", "gap=0", "seconds=60", "beat=1000"], ["seconds=120", "beat=1000"], 150, wifi=False)
    if not logs:
        return
    talker, reader = logs
    quiet = {"A": max(talker.numbers("QUIET "), default=0), "B": max(reader.numbers("QUIET "), default=0)}
    frames = reader.heard()[0]
    verdict(check, frames > 0 and not cuts(talker) and not cuts(reader) and max(quiet.values()) < 10_000,
            f"{frames} messages of 1 MiB. {why_cut(talker, reader)}The longest time without a byte from the other phone: "
            f"{', '.join(f'{name} {seconds(value)}' for name, value in quiet.items())}")


def nearby_away(serials, check, way):
    """Phone B stops looking at the app for 60 s, and comes back. What Android lets it do meanwhile is asked here."""
    marks = {}

    def meanwhile():
        pause(5, "starting the apps")
        reader = Android("b", OUT / check, serials[1])
        marks["left"] = now()
        reader.adb("shell", "input", "keyevent", "KEYCODE_HOME" if way == "background" else "KEYCODE_SLEEP")
        pause(60, "phone B is away")
        marks["back"] = now()
        reader.adb("shell", "input", "keyevent", "KEYCODE_WAKEUP")
        if way == "background":
            reader.adb("shell", "am", "start", "-n", f"{ANDROID_APP}/{ANDROID_APP}.MainActivity")

    logs = nearby_talk(serials, check, ["frame=1024", "gap=200", "seconds=90"], ["seconds=150"], 120, meanwhile=meanwhile)
    if not logs:
        return
    talker, reader = logs
    gone = first(talker.rosters(marks["left"]), lambda size: size < 2)
    gone = gone if gone and talker.lines("SENT ") and gone < talker.lines("SENT ")[0][0] else None
    verdict(check, None, f"phone B {way} for 60 s: phone A {'let it go after ' + seconds(gone - marks['left']) if gone else 'kept it'}. "
                         f"B read {reader.heard()[0]} frames, and missed {len(reader.lines('JUMP'))}. {why_cut(talker, reader)}")


def nearby_slow(serials, check):
    logs = nearby_talk(serials, check, ["frame=16384", "gap=0", "seconds=60"], ["delay=500", "seconds=400"], 420, wifi=False)
    if not logs:
        return
    talker, reader = logs
    sent, got, jumps = talker.numbers("SENT "), reader.heard()[0], len(reader.lines("JUMP"))
    left_early = [at for at, size in talker.rosters() if size < 2 and talker.lines("READY")[0][0] < at < talker.lines("SENT ")[0][0]] if sent else [0]
    verdict(check, bool(sent) and got == sent[0] and not jumps and not left_early,
            f"sent {sent}, read {got}, {jumps} jumps. The slow phone {'was let go' if left_early else 'stayed'}")


def nearby_old(serials, check, old_hosts):
    host, joiner = nearby_pair(serials, check)
    (host if old_hosts else joiner).old = True
    try:
        host.start("talk", "seconds=5")
        pause(3, "starting the apps")
        joiner.start("read", "seconds=5")
        pause(45, "the two look for each other")
    finally:
        for phone in (host, joiner):
            phone.end()
    logs = {phone.old: Log(phone) for phone in (host, joiner)}
    met = ["old" if old else "new" for old, log in logs.items() if first(log.rosters(), lambda size: size > 1)]
    ran = all(log.lines("pid=") for log in logs.values())
    verdict(check, ran and not met, f"{'both ran' if ran else 'ONE DID NOT RUN'}. {'The ' + ' and the '.join(met) + ' one LISTED the other' if met else 'Neither listed the other'}")


def nearby_quit(serials, check, hosts):
    """
    Phone A breaks off just after it has asked the radio for something, a dozen times or so. kuilt then hangs up right behind the request. If Nearby
    drops that, a connection stays open that nobody has: B waits in vain, or A cannot get through to B any more.
    """
    quitter, other = nearby_pair(serials, check)
    try:
        first_up, second = (quitter, other) if hosts else (other, quitter)
        for phone in (first_up, second):
            phone.start("quit" if phone is quitter else "stand", f"host={int(phone is first_up)}", "seconds=420")
            pause(3, "starting the apps")
        quitter.wait("PROBE-END", 420)
        other.wait("PROBE-END", 30)
    finally:
        for phone in (quitter, other):
            phone.end()
    a, b = Log(quitter), Log(other)
    quits, missed, met = a.lines("QUIT "), a.lines("NEVER-ASKED"), a.lines("MET ")
    refused = [text for log in (a, b) for text in re.findall(r".*ALREADY_CONNECTED.*", log.text)]
    # A host says it in kuilt's own line, and a joiner in the probe's.
    waited = [text for text in re.findall(r"(?:nearby\.host\.attempt-failed|ATTEMPT-FAILED) .*", b.text) if re.search(r"did not end within|no handshake within", text)]
    verdict(check, bool(quits) and not missed and bool(met) and not refused and not waited,
            f"broke off {len(quits)} times{f', and {len(missed)} times nothing came to break off' if missed else ''}. "
            f"{'Then they met ' + met[0][1].removeprefix('MET ') if met else 'THEN THEY NEVER MET'}. "
            f"B waited in vain {len(waited)} times, and the radio said {len(refused)} times that the two were still connected. {' '.join((waited + refused)[:2])}")


def nearby_walk(serials, check):
    def meanwhile():
        ask("PICK UP PHONE B, unplug it, and walk away from phone A, through walls if you can, until its screen turns RED.\n"
            "    Bring it back and plug it in again. There are five minutes for that.")

    wait_for_enter("The next check is a walk with phone B, and has to be done within five minutes. Wait until you have the time.")
    talker, reader = nearby_pair(serials, check)
    for phone in (talker, reader):
        phone.wifi(False)
    pause(5, "starting the apps")
    try:
        talker.start("talk", "frame=1000", "gap=1000", "seconds=300", "beat=1000")
        pause(3, "starting the apps")
        reader.start("read", "seconds=300", "beat=1000")
        if not talker.wait("READY", 60):
            return verdict(check, False, "the phones never met")
        meanwhile()
        talker.wait("PROBE-END", 330)
        wait_for_enter("Is phone B back on its cable?")
        kept = reader.adb("logcat", "-d", "-v", "raw", "kuilt-check:V", "*:I")
        reader.console.write_text(kept)
    finally:
        for phone in (talker, reader):
            phone.end()
            phone.wifi(True)
    ends = {}
    for name, log in (("A", Log(talker)), ("B", Log(reader))):
        gone = first(log.rosters(log.lines("READY")[0][0] if log.lines("READY") else 0), lambda size: size < 2)
        heard = [at for at, _ in log.lines("alive")]
        ends[name] = gone and heard and gone - max((at for at in heard if at <= gone), default=gone)
    verdict(check, all(end is not None and end is not False and end <= 40_000 for end in ends.values()),
            f"from the last sign of the other phone to its leaving: {', '.join(f'{name} {seconds(end or None)}' for name, end in ends.items())}")


def androids(serials, wanted):
    run({
        "meet": lambda name: nearby_meet(serials, name),
        "meet-swapped": lambda name: nearby_meet(serials, name, swap=True),
        "last-bytes": lambda name: nearby_last_bytes(serials, name),
        "last-bytes-swapped": lambda name: nearby_last_bytes(serials, name, swap=True),
        "no-flush": lambda name: nearby_last_bytes(serials, name, flush=False),
        "slow-bluetooth": lambda name: nearby_slow(serials, name),
        "beside-bluetooth": lambda name: nearby_beside(serials, name),
        "background": lambda name: nearby_away(serials, name, "background"),
        "dark": lambda name: nearby_away(serials, name, "dark"),
        "old-joins": lambda name: nearby_old(serials, name, old_hosts=False),
        "old-hosts": lambda name: nearby_old(serials, name, old_hosts=True),
        "quit-joining": lambda name: nearby_quit(serials, name, hosts=False),
        "quit-hosting": lambda name: nearby_quit(serials, name, hosts=True),
        "walk": lambda name: nearby_walk(serials, name),
    }, wanted)


# ── installing ──────────────────────────────────────────────────────────────────


def do(*command, cwd=HERE.parent):
    print("+ " + " ".join(map(str, command)), flush=True)
    if subprocess.run([str(part) for part in command], cwd=cwd).returncode:
        sys.exit("that failed, and nothing after it was done")


def install(kind, phones):
    gradle = ("./gradlew", "--no-daemon", "-PincludeSpike")
    if kind == "android":
        for old in ((), (f"-PoldKuilt={OLD_KUILT}",)):
            do(*gradle, *old, ":spike-nearby:assembleDebug")
            for phone in phones:
                do(ADB, "-s", phone, "install", "-r", "-g", HERE / "nearby/build/outputs/apk/debug/spike-nearby-debug.apk")
        return
    built = HERE / "build/xcode"
    do(*gradle, ":spike:linkDebugFrameworkIosArm64", ":spike:linkReleaseExecutableMacosArm64")
    do("xcodegen", "generate", cwd=HERE / "app")
    do("xcodebuild", "-project", "SpikeNw.xcodeproj", "-scheme", "SpikeNw", "-configuration", "Debug", "-destination", "generic/platform=iOS",
       "-derivedDataPath", built, "-allowProvisioningUpdates", "-quiet", "build", cwd=HERE / "app")
    for phone in phones:
        do("xcrun", "devicectl", "device", "install", "app", "--device", phone, built / "Build/Products/Debug-iphoneos/SpikeNw.app")


def run(checks, wanted):
    unknown = set(wanted) - set(checks)
    if unknown:
        sys.exit(f"no such check: {', '.join(sorted(unknown))}. There are: {', '.join(checks)}")
    names = list(wanted or checks)
    for number, name in enumerate(names, 1):
        PROGRESS.tell(f"\n### {number} of {len(names)}: {name}")
        PROGRESS.begin(name, f"{number}/{len(names)}")
        try:
            checks[name](name)
        finally:
            PROGRESS.end()


def note_phones(kind, phones):
    """Which phones, and which version of their system. A result counts for those."""
    with open(OUT / "phones.txt", "w") as file:
        for phone in phones:
            command = (["xcrun", "devicectl", "device", "info", "details", "--device", phone] if kind == "iphone" else
                       [ADB, "-s", phone, "shell", "getprop ro.product.model; getprop ro.build.version.release; dumpsys package com.google.android.gms | grep -m1 versionName"])
            said = subprocess.run(command, capture_output=True, text=True).stdout
            print(f"== {phone}\n{said}", file=file)
            model = re.search(r"marketing ?name: (.+)", said, re.IGNORECASE)
            if model:
                MODELS[phone] = model[1].strip()


def main():
    if len(sys.argv) == 5 and sys.argv[1] == "install" and sys.argv[2] in ("iphone", "android"):
        return install(sys.argv[2], sys.argv[3:])
    if len(sys.argv) < 2 or sys.argv[1] not in ("iphone", "android", "mac"):
        sys.exit(__doc__)
    kind, rest = sys.argv[1], sys.argv[2:]
    if kind != "mac" and len(rest) < 2:
        sys.exit(__doc__)
    OUT.mkdir(parents=True)
    if kind != "mac":
        note_phones(kind, rest[:2])
    try:
        if kind == "android":
            androids(rest[:2], rest[2:])
        elif kind == "iphone":
            iphones(Rig(lambda folder: (IPhone("A", folder, rest[0]), IPhone("B", folder, rest[1]))), rest[2:], hands=True)
        else:
            iphones(Rig(lambda folder: (MacPeer("A", folder), MacPeer("B", folder))), rest, hands=False)
    finally:
        summary = "\n".join(f"{word:8} {check}: {detail}" for check, word, detail in RESULTS)
        (OUT / "summary.txt").write_text(summary + "\n")
        print(f"\n===== {OUT}/summary.txt =====\n{summary}")
    sys.exit(any(word == "FAIL" for _, word, _ in RESULTS))


if __name__ == "__main__":
    main()
