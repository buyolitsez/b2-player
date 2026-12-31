"""The phone of the tests: the app in an Android emulator with root, its settings pointing at the test bucket."""
import contextlib
import json
import re
import subprocess
import tempfile
import time
from xml.sax.saxutils import escape

import uiautomator2

from conftest import until
from fake_b2 import BUCKET

APP = "dev.buyolitsez.b2player"
DATA = f"/data/data/{APP}"
DOWNLOADS = f"/data/media/0/Android/data/{APP}/files/offline"


def prefs(values):
    """An Android preferences file."""
    def entry(k, v):
        if isinstance(v, bool):
            return f'<boolean name="{k}" value="{str(v).lower()}" />'
        return f'<string name="{k}">{escape(v)}</string>'
    return "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>" + "".join(entry(k, v) for k, v in values.items()) + "</map>\n"


class Phone:
    name = "phone"

    def __init__(self, apk, port, signals):
        self.url = f"http://10.0.2.2:{port}"  # this machine, seen from the emulator
        root = subprocess.run(["adb", "wait-for-device", "root"], capture_output=True, text=True)
        assert root.returncode == 0, f"adb root: {root.stdout}{root.stderr}"
        subprocess.run(["adb", "wait-for-device"], check=True)
        subprocess.run(["adb", "install", "-r", "-g", apk], check=True, capture_output=True)
        # the server for signals is on localhost for the phone too, as state/signal.json has it for all
        subprocess.run(["adb", "reverse", f"tcp:{signals}", f"tcp:{signals}"], check=True, capture_output=True)
        self.shell(f"dumpsys deviceidle whitelist +{APP}")
        # On a slow machine the launcher stops responding after the boot, and the dialog about it covers the app.
        self.shell("settings put global hide_error_dialogs 1; am force-stop com.google.android.apps.nexuslauncher")
        # Only the test bucket: no real B2, no updates of the app from GitHub.
        for tables in ("iptables", "ip6tables"):
            self.shell(f"{tables} -I OUTPUT -p tcp --dport 443 -j REJECT")
        # Without HTTPS Android takes the Wi-Fi for a broken one, and may not come back to it once it was off.
        self.shell("settings put global captive_portal_mode 0")
        # Wi-Fi as at home: on a metered network the app in the background looks for the computers only once a minute.
        self.shell("svc wifi enable; svc data disable")
        until("the emulator is on an unmetered network", self.unmetered)
        # Now and then the Wi-Fi of a new emulator doesn't reach this machine: then it connects again.
        for _ in range(5):
            if self.reaches(port):
                break
            print("Wi-Fi without a way out:", self.shell("ip addr show wlan0; ip route show table all | grep wlan0 || true"))
            with self.offline():
                time.sleep(2)
        else:
            raise AssertionError("the emulator does not reach the test bucket")
        self.uid = self.shell(f"stat -c %u {DATA}").strip()
        self.ui = uiautomator2.connect()
        self.ui.implicitly_wait(15)

    def shell(self, command, data=None):
        r = subprocess.run(["adb", "shell", command], input=data, capture_output=True, text=True)
        assert r.returncode == 0, f"{command}: {r.stdout}{r.stderr}"
        return r.stdout

    def reaches(self, port):
        return subprocess.run(["adb", "shell", f"echo | timeout 5 nc 10.0.2.2 {port}"], capture_output=True).returncode == 0

    def unmetered(self):
        out = self.shell("dumpsys connectivity")
        default = re.search(r"Active default network: (\d+)", out)
        return default and re.search(rf"NetworkAgentInfo\{{.*network\{{{default[1]}\}}.*NOT_METERED", out)

    @contextlib.contextmanager
    def offline(self):
        self.shell("svc wifi disable")
        try:
            until("the emulator has no network", lambda: "Active default network: none" in self.shell("dumpsys connectivity"))
            yield
        finally:
            self.shell("svc wifi enable")
            until("the network is back", self.unmetered, 60)

    def start(self):
        """The app as newly installed, signed in, on the screen."""
        self.stop()
        self.shell("logcat -c")
        self.shell(f"rm -rf {DATA}/files {DATA}/cache {DATA}/databases {DATA}/no_backup {DATA}/shared_prefs {DOWNLOADS}; mkdir {DATA}/shared_prefs")
        auth = {"apiUrl": self.url, "downloadUrl": self.url, "token": "token", "accountId": "account", "bucketId": "bucket",
                "at": int(time.time() * 1000), "canWrite": True}
        files = {"b2": {"keyId": "key", "appKey": "key", "bucket": BUCKET, "auth": json.dumps(auth)},
                 "prefs": {"askedStorage": True, "askedBattery": True, "autoDownloadLiked": False, "onlineLyrics": False, "uploadLogs": False, "verboseLogs": True}}
        for name, values in files.items():
            self.shell(f"cat > {DATA}/shared_prefs/{name}.xml", prefs(values))
        self.shell(f"chown -R {self.uid}:{self.uid} {DATA}/shared_prefs && restorecon -R {DATA}")
        self.open()
        if not self.ui(text="First").wait(timeout=60):
            shown = re.findall(r' text="([^"]+)"', self.ui.dump_hierarchy())
            raise AssertionError(f"the library does not show, on the screen: {shown}\n{self.log()}")

    def stop(self):
        self.shell(f"am force-stop {APP}")

    def open(self):
        self.shell(f"am start -W -n {APP}/.MainActivity")

    def put_download(self, track, data):
        """The track as the app keeps it once downloaded."""
        path = f"{DOWNLOADS}/{track}"
        with tempfile.NamedTemporaryFile() as f:
            f.write(data)
            f.flush()
            self.shell(f"mkdir -p {path.rsplit('/', 1)[0]}")
            subprocess.run(["adb", "push", f.name, path], check=True, capture_output=True)
        self.shell(f"chown -R {self.uid}:ext_data_rw {DOWNLOADS} && chmod -R 770 {DOWNLOADS}")

    def home(self):
        self.ui.press("home")

    def glance(self):
        """The app is opened and left before its player has connected, as when the phone is unlocked: it is held still meanwhile,
        once it has stopped after the last visit."""
        self.shell(f"sleep 2; pid=$(pidof {APP}); kill -STOP $pid; cmd activity start-activity -n {APP}/.MainActivity; sleep 0.7;"
                   "input keyevent HOME; sleep 1.5; kill -CONT $pid; sleep 1")

    def now_playing(self):
        """Opens Now playing with a tap on the notification's intent."""
        self.shell(f"am start -W -n {APP}/.MainActivity --ez openNowPlaying true")
        assert self.ui(description="Devices").wait(timeout=15)
        time.sleep(1)  # it slides up; a tap meanwhile would land beside the button

    def play_album(self, name, button="Play"):
        self.ui(text=name).click()
        self.ui(description=button).click()

    def play_on(self, device):
        self.now_playing()
        self.ui(description="Devices").click()
        self.ui(text=device).click()

    def tap(self, description):
        """A button of Now playing."""
        self.now_playing()
        self.ui(description=description).click()

    def play_from_shade(self):
        self.ui.open_notification()
        self.ui(description="Play", packageName="com.android.systemui").click()
        self.ui.press("back")

    def like_from_shade(self):
        self.ui.open_notification()
        self.ui(description="Like", packageName="com.android.systemui").click()
        self.ui.press("back")

    def state(self):
        """(playing, title of the track, position in seconds), from the media session."""
        out = self.shell("dumpsys media_session; cat /proc/uptime")
        app = out.partition(f"package={APP}")[2]
        s = re.search(r"state=PlaybackState \{state=(?:\w+\()?(\d+)\)?, position=(\d+).*?speed=([\d.]+), updated=(\d+)", app)
        track = re.search(r"description=(.*?), ", app)
        if not s or not track:
            return False, "", 0
        state, position, speed, updated = int(s[1]), int(s[2]), float(s[3]), int(s[4])
        if state == 3:
            position += (float(out.splitlines()[-1].split()[0]) * 1000 - updated) * speed
        return state == 3, track[1], position / 1000

    def screenshot(self, path):
        self.ui.screenshot(path)

    def log(self):
        lines = self.shell("logcat -d -v time | grep -E 'B2P/|AndroidRuntime' || true").splitlines()
        return "\n".join(line for line in lines if "\tat " not in line)
