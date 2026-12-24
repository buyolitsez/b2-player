"""Temporary check, not to be merged: an artist deleted on the phone."""
import time

import fake_b2
from conftest import until
from library import LONG


def test_delete_an_artist(bucket, phone, monkeypatch):
    put = fake_b2.Bucket.put

    def slow(self, name, data):
        if data is None:
            time.sleep(0.15)
        return put(self, name, data)
    monkeypatch.setattr(fake_b2.Bucket, "put", slow)

    def left():
        return sum(bucket.current("music/" + t) is not None for t in LONG)
    ui = phone.ui
    ui(text="Long").click()
    ui(text="Long Artist").click()
    assert ui(text="Albums").wait(timeout=15)
    time.sleep(1)
    _, y = ui(description="Shuffle").center()
    ui.click(126 * ui.window_size()[0] // 411, y)
    ui(text="Delete from bucket").click()
    ui(text="Delete").click()
    began = time.time()
    until("the deletion began", lambda: left() < len(LONG))
    until("the listing for the computer", lambda: bucket.current("state/deleted.tsv"), 1)
    ui.press("back")
    assert ui(text="First").wait(timeout=10)
    assert ui(text="Long").wait_gone(timeout=5)
    print(f"gone from the library after {time.time() - began:.1f} s, {left()} of {len(LONG)} files not hidden yet")
    assert left() > 0
    until("all files are hidden", lambda: left() == 0, 90)
    assert sorted(bucket.current("state/deleted.tsv")["data"].decode().split("\n")[:-1]) == LONG
    assert not ui(text="Long").exists and ui(text="Second").exists
