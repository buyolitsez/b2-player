import base64
import gzip
import io
import json
import time

from conftest import until
from phone import APP, DATA

DAY = 86400


def test_period(bucket, phone, capfd):
    def show(name):
        im = phone.ui.screenshot().convert("RGB")
        im.thumbnail((540, 1200))
        b = io.BytesIO()
        im.save(b, "JPEG", quality=50)
        with capfd.disabled():
            print(f"\nSHOT {name} {base64.b64encode(b.getvalue()).decode()}", flush=True)

    def on(text):
        until(f"shows {text}", lambda: phone.ui(textContains=text).exists)

    def albums(*names):
        until(f"albums are {names}", lambda: [n for n in ("First", "Second", "Long") if phone.ui(text=n).exists] == list(names))

    def forward(days):
        phone.stop()
        phone.shell(f"settings put global auto_time 0; date @{int(time.time()) + days * DAY}")
        phone.open()

    now = int(time.time())
    kept = bucket.current("catalog.json.gz")["data"]
    catalog = json.loads(gzip.decompress(kept))
    for a in catalog["albums"]:
        a["added"] = now - {"First": 2, "Second": 5, "Long": 20}[a["title"]] * DAY
    bucket.put("catalog.json.gz", gzip.compress(json.dumps(catalog).encode()))
    try:
        phone.start()
        phone.ui(text="By artist").click()
        phone.ui(text="Recently added").click()
        phone.ui(text="All time").click()
        time.sleep(2)
        phone.ui(text="Second Artist").click()
        time.sleep(2)
        show("sheet")
        on("Since ")
        phone.ui.press("back")
        time.sleep(1)
        albums("First", "Second")
        forward(3)
        on("Since ")
        albums("First", "Second")
        show("three-days-later")
        phone.ui(textContains="Since ").click()
        phone.ui(text="Week").click()
        on("Last 7 days")
        show("week")
        phone.ui.press("back")
        time.sleep(1)
        albums("First")
        forward(6)
        on("Nothing added in this period")
        # the setting of the version before
        phone.stop()
        f = f"{DATA}/shared_prefs/prefs.xml"
        phone.shell(f"sed -i 's/name=\"recentPeriod\" value=\"-7\"/name=\"recentDays\" value=\"9\"/' {f}; grep -q recentDays {f}")
        phone.shell(f"date @{int(time.time())}")
        phone.open()
        on("9 days")
        albums("First", "Second")
    finally:
        phone.shell(f"date @{int(time.time())}")
        bucket.put("catalog.json.gz", kept)
