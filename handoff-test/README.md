# Handoff tests

Playback handed over between the phone and the two computers, with the real programs: two cmus with the `cmus-b2`
scripts ("mac" and "arch") and the app in an Android emulator, over a B2 bucket kept in memory. The real bucket,
phone and computers are never touched: the scripts and the app are signed in to the test bucket, and the emulator
is cut off from HTTPS.

GitHub runs them on every pull request of this repository and of the cmus fork (`.github/workflows/handoff.yml`).

| File | What |
|---|---|
| `fake_b2.py` | the bucket and the part of the B2 API that the app, rclone and `cmus-b2-now` use |
| `fake_ntfy.py` | the server that the players tell each other through what changed |
| `library.py` | the music: three albums of the same quiet three minutes, and their catalog |
| `computer.py` | a cmus in tmux, with its own home and processes, set up as on the Mac and Arch |
| `phone.py` | the app in the emulator: its settings, taps, and what its media session plays |
| `conftest.py` | sets everything up anew for each test; checks in each that two devices don't play together |
| `test_computers.py`, `test_phone.py` | the scenarios |
| `test_state.py` | two devices that write the same file of `state/` at once |

Without an emulator, on Linux with `pulseaudio rclone ffmpeg tmux` (about half a minute):

```bash
(cd ../../cmus && ./configure prefix=$PWD/installed && make && make install)
python3 -m pytest test_computers.py test_state.py --cmus=../../cmus
```

With the phone, add `test_phone.py --apk=<app-release.apk>` with one emulator on adb. It must be a `google_apis`
image (root), and only a spare one: the app's data in it is wiped for each test.
