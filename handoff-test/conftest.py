import json
import os
import subprocess
import threading
import time
from pathlib import Path

import pytest

import fake_b2
import fake_ntfy
import library
from computer import Computer

NOW = "state/now-playing.json"
SCREENS = Path(__file__).parent / "screens"  # the phone at the end of each test
DAY = 24 * 3600 * 1000


def pytest_configure(config):
    config.addinivalue_line("markers", "without_signals: the players look in the bucket from time to time instead")


def pytest_addoption(parser):
    parser.addoption("--cmus", required=True, help="where the cmus fork is: its contrib/, and it built and installed into installed/")
    parser.addoption("--apk", help="the app, for the tests with the phone (an emulator on adb)")


def until(what, check, timeout=30):
    """Waits for check() to be true and returns it."""
    end = time.time() + timeout
    while not (result := check()):
        assert time.time() < end, f"not in {timeout} s: {what}"
        time.sleep(0.2)
    return result


def plays(device, track, position=None):
    """Waits for the device to play the track, from the position if given."""
    def check():
        playing, now, at = device.state()
        return playing and library.title(now) == library.title(track) and (position is None or abs(at - position) < 8)
    until(f"{device.name} plays {track}" + (f" at {position:.0f} s" if position is not None else ""), check)


def stops(device):
    until(f"{device.name} stops", lambda: not device.state()[0])


def written(bucket, device, playing=True):
    """Waits for the device to be the one that wrote the session last, and returns that."""
    def check():
        h = bucket.get_json(NOW)
        return h if h and h["device"] == device and h["playing"] == playing and "to" not in h else None
    return until(f"{device} wrote {'its play' if playing else 'its pause'}", check)


def from_device(bucket, device, queue, past=(), playing=False, position=60, age=0, **more):
    """The device played the queue, as it writes that and tells the others."""
    now = int(time.time() * 1000) - age
    bucket.put_json(NOW, {"version": 1, "track": queue[0], "past": list(past), "queue": list(queue), "position_ms": position * 1000, "playing": playing,
                          "time": now, "device": device, "session": now - 1000, "name": "Test", "source": "", "shuffle": False, **more})
    fake_ntfy.publish(json.dumps({"by": device, "file": NOW}))


def changed(bucket, name, value):
    """Another device wrote the file and tells the others."""
    bucket.put_json(name, value)
    fake_ntfy.publish(json.dumps({"by": "other", "file": name}))


class Watcher:
    """Looks at the devices all the time, for the moments when two of them play."""

    def __init__(self, devices):
        self.devices, self.seen, self.running = devices, [], True
        self.thread = threading.Thread(target=self.run, daemon=True)
        self.thread.start()

    def run(self):
        while self.running:
            self.seen.append((time.time(), {d.name: d.state() for d in self.devices}))
            time.sleep(0.3)

    def stop(self):
        self.running = False
        self.thread.join()

    def longest_together(self):
        """How long two devices played at once, without a break, in seconds."""
        longest, since = 0, None
        for at, states in self.seen:
            if sum(playing for playing, _, _ in states.values()) > 1:
                since = since or at
                longest = max(longest, at - since)
            else:
                since = None
        return longest

    def report(self):
        """What each device played, a line per change."""
        lines, last = [], None
        for at, states in self.seen:
            now = {name: (playing, track.rsplit("/", 1)[-1]) for name, (playing, track, _) in states.items()}
            if now != last:
                lines.append(time.strftime("%H:%M:%S ", time.localtime(at)) + "   ".join(
                    f"{name} {'▶' if playing else '⏸'} {track.rsplit('/', 1)[-1]} {pos:.0f}s" for name, (playing, track, pos) in states.items()))
            last = now
        return "\n".join(lines)


@pytest.fixture(scope="session")
def world(tmp_path_factory, request):
    """What stays between the tests: the bucket, its server and the sound."""
    folder = tmp_path_factory.mktemp("handoff")
    bucket = fake_b2.Bucket()
    (folder / "music").mkdir()
    library.fill(bucket, folder / "music")
    port, signals = fake_b2.serve(bucket), fake_ntfy.serve()
    sound = subprocess.Popen(["pulseaudio", "-n", "--daemonize=no", "--exit-idle-time=-1", "--use-pid-file=no", "--load=module-null-sink",
                              f"--load=module-native-protocol-unix socket={folder}/pulse"], stderr=subprocess.DEVNULL)
    until("the sound server runs", (folder / "pulse").exists)
    cmus = Path(request.config.getoption("--cmus")).resolve()
    computers = [Computer(name, folder, cmus, folder / "music", port) for name in ("mac", "arch")]
    yield bucket, computers, port, signals
    sound.terminate()
    sound.wait()


@pytest.fixture(scope="session")
def installed_phone(world, request):
    from phone import Phone
    return Phone(request.config.getoption("--apk"), *world[2:])


@pytest.fixture
def bucket(world, request):
    """The bucket with the music, nothing played yet; for a test marked without_signals the players find no server for them."""
    bucket = world[0]
    bucket.remove("state/")
    bucket.unreachable = ()
    bucket.put_json("state/likes.json", {"added": [], "removed": []})
    if not request.node.get_closest_marker("without_signals"):
        bucket.put_json("state/signal.json", {"url": f"http://localhost:{world[3]}", "topic": fake_ntfy.TOPIC, "token": "token"})
    return bucket


@pytest.fixture
def computers(world, bucket):
    computers = world[1]
    for c in computers:
        c.start()
    for c in computers:
        until(f"cmus runs on {c.name}", lambda: "library" in c.screen())
        c.keys("u")
    for c in computers:
        until(f"the library on {c.name}", c.loaded)
    yield computers
    for c in computers:
        c.stop()


@pytest.fixture
def mac(computers):
    return computers[0]


@pytest.fixture
def arch(computers):
    return computers[1]


@pytest.fixture
def phone(installed_phone, computers):
    installed_phone.start()
    yield installed_phone
    installed_phone.stop()


@pytest.fixture(autouse=True)
def one_plays(request, bucket, computers):
    """In every test: the devices never play together for longer than it takes the one before to see the other play."""
    devices = [*computers, *([request.getfixturevalue("phone")] if "phone" in request.fixturenames else [])]
    watcher = Watcher(devices)
    yield
    watcher.stop()
    if "phone" in request.fixturenames:
        SCREENS.mkdir(exist_ok=True)
        devices[-1].screenshot(SCREENS / f"{request.node.name}.png")
    print(watcher.report())
    print(f"Together for {watcher.longest_together():.1f} s")
    print(f"{NOW}: {bucket.get_json(NOW)}")
    for d in devices:
        print(d.log() if d.name == "phone" else f"{d.name}: {d.screen().rstrip().splitlines()[-1:]}")
    assert watcher.longest_together() < (10 if request.node.get_closest_marker("without_signals") else 4)
