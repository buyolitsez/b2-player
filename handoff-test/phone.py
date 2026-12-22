"""The phone of the tests: the app in an Android emulator with root, its settings pointing at the test bucket."""
import json
import re
import subprocess
import time
from xml.sax.saxutils import escape

import uiautomator2

from fake_b2 import BUCKET

APP = "dev.buyolitsez.b2player"
DATA = f"/data/data/{APP}"


def prefs(values):
    """An Android preferences file."""
    def entry(k, v):
        if isinstance(v, bool):
            return f'<boolean name="{k}" value="{str(v).lower()}" />'
        return f'<string name="{k}">{escape(v)}</string>'
    return "<?xml version='1.0' encoding='utf-8' standalone='yes' ?>\n<map>" + "".join(entry(k, v) for k, v in values.items()) + "</map>\n"


class Phone:
    name = "phone"

    def __init__(self, apk, port):
        self.url = f"http://10.0.2.2:{port}"  # this machine, seen from the emulator
        subprocess.run(["adb", "root"], check=True, capture_output=True)
        subprocess.run(["adb", "wait-for-device"], check=True)
        subprocess.run(["adb", "install", "-r", "-g", apk], check=True, capture_output=True)
        self.shell(f"dumpsys deviceidle whitelist +{APP}")
        # Only the test bucket: no real B2, no updates of the app from GitHub.
        for tables in ("iptables", "ip6tables"):
            self.shell(f"{tables} -I OUTPUT -p tcp --dport 443 -j REJECT")
        # Wi-Fi as at home: on a metered network the app in the background looks for the computers only once a minute.
        self.shell("svc wifi enable; svc data disable")
        print(self.shell("cmd netpolicy list wifi-networks; settings get global mobile_data; dumpsys connectivity | grep -E 'Active default network|NetworkAgentInfo' | cut -c1-900; true"))
        for line in self.shell("cmd netpolicy list wifi-networks").splitlines():
            print(line, self.shell(f"cmd netpolicy set metered-network '{line.rsplit(';', 1)[0]}' false 2>&1; true"))
        print(self.shell("cmd netpolicy list wifi-networks; dumpsys connectivity | grep -oE 'Active default network.*|NOT_METERED'; true"))
        self.uid = self.shell(f"stat -c %u {DATA}").strip()
        self.ui = uiautomator2.connect()
        self.ui.implicitly_wait(15)

    def shell(self, command, data=None):
        r = subprocess.run(["adb", "shell", command], input=data, capture_output=True, text=True)
        assert r.returncode == 0, f"{command}: {r.stdout}{r.stderr}"
        return r.stdout

    def start(self):
        """The app as newly installed, signed in, on the screen."""
        self.stop()
        self.shell("logcat -c")
        self.shell(f"rm -rf {DATA}/files {DATA}/cache {DATA}/databases {DATA}/no_backup {DATA}/shared_prefs; mkdir {DATA}/shared_prefs")
        auth = {"apiUrl": self.url, "downloadUrl": self.url, "token": "token", "accountId": "account", "bucketId": "bucket",
                "at": int(time.time() * 1000), "canWrite": True}
        files = {"b2": {"keyId": "key", "appKey": "key", "bucket": BUCKET, "auth": json.dumps(auth)},
                 "prefs": {"askedStorage": True, "askedBattery": True, "autoDownloadLiked": False, "onlineLyrics": False, "uploadLogs": False, "verboseLogs": True}}
        for name, values in files.items():
            self.shell(f"cat > {DATA}/shared_prefs/{name}.xml", prefs(values))
        self.shell(f"chown -R {self.uid}:{self.uid} {DATA}/shared_prefs && restorecon -R {DATA}")
        self.open()
        assert self.ui(text="First").wait(timeout=60), "the library does not show"

    def stop(self):
        self.shell(f"am force-stop {APP}")

    def open(self):
        self.shell(f"am start -W -n {APP}/.MainActivity")

    def home(self):
        self.ui.press("home")

    def now_playing(self):
        """Opens Now playing with a tap on the notification's intent."""
        self.shell(f"am start -W -n {APP}/.MainActivity --ez openNowPlaying true")
        assert self.ui(description="Devices").wait(timeout=15)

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
        lines = self.shell("logcat -d -v time | grep -E 'B2P/|AndroidRuntime'").splitlines()
        return "\n".join(line for line in lines if "\tat " not in line)
