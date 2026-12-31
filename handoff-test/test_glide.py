"""TEMPORARY: removed before the merge."""
import re
import subprocess
import time

from conftest import plays
from library import LONG


def test_glide(bucket, phone, tmp_path):
    phone.shell("settings put global animator_duration_scale 1")
    phone.play_album("Long")
    plays(phone, LONG[0])
    phone.now_playing()
    phone.ui(text="Next").click()
    assert phone.ui(text="Long 001").wait(timeout=10)
    time.sleep(1)
    w, h = phone.ui.window_size()
    for flings in (1, 6):
        for _ in range(flings):
            phone.shell(f"input swipe {w // 3} {h * 3 // 4} {w // 3} {h // 4} 80")
            time.sleep(0.8)
        time.sleep(2)
        rows = lambda: re.findall(r'text="(Long \d+)"', phone.ui.dump_hierarchy())
        before = rows()
        assert "Long 001" not in before
        rec = subprocess.Popen(["adb", "shell", "screenrecord --time-limit 6 /sdcard/g.mp4"])
        time.sleep(2.5)
        phone.ui(text="Now playing").click()
        rec.wait()
        after = rows()
        subprocess.run(["adb", "pull", "/sdcard/g.mp4", str(tmp_path / "g.mp4")], check=True, capture_output=True)
        out = subprocess.run(["ffmpeg", "-i", str(tmp_path / "g.mp4"), "-vf", "crop=iw:ih*0.6:0:ih*0.25,mpdecimate,showinfo", "-f", "null", "-"], capture_output=True, text=True).stderr
        print("GLIDE", flings, before[:3], "->", after[:3], "frames at", re.findall(r"pts_time:([\d.]+)", out))
        assert after[0] == "Long 001"
        assert not phone.ui(text="Now playing").exists
